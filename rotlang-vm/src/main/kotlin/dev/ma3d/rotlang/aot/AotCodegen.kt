package dev.ma3d.rotlang.aot

import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.vm.BinaryOp
import dev.ma3d.rotlang.vm.Expr
import dev.ma3d.rotlang.vm.FunctionDecl
import dev.ma3d.rotlang.vm.Parameter
import dev.ma3d.rotlang.vm.Pattern
import dev.ma3d.rotlang.vm.Program
import dev.ma3d.rotlang.vm.SourceSpan
import dev.ma3d.rotlang.vm.Stmt
import dev.ma3d.rotlang.vm.UnaryOp
import dev.ma3d.rotlang.vm.containsYield

/**
 * AST -> Rust code generator for the AOT subset documented in [RotlangAot].
 *
 * Every Rotlang function/lambda becomes a Rust `fn(&[Cell], &[Value]) -> R`.
 * Locals are plain `Value`s unless a lambda captures them, in which case
 * they are boxed in `Rc<RefCell<Value>>` cells (shared mutation, VM parity).
 * `try` bodies run in an immediately-called closure returning
 * `Result<RotFlow, Thrown>` so `return`/`break`/`continue` crossing a try
 * boundary propagate as data instead of escaping the catch.
 */
internal class AotCodegen(
    private val program: Program,
    private val options: AotOptions,
) {
    private val diagnostics: MutableList<AotDiagnostic> = mutableListOf()
    private val warnings: MutableList<String> = mutableListOf()
    private val functions: Map<String, FunctionDecl> = program.functions.associateBy { it.name }
    private val functionRustNames: Map<String, String> =
        program.functions
            .mapIndexed { index, function ->
                function.name to "rot_fn_${sanitize(function.name)}_$index"
            }.toMap()
    private val globals: List<Stmt.Declare> = program.body.filterIsInstance<Stmt.Declare>()
    private val globalNames: Set<String> = globals.map { it.name }.toSet()
    private val globalRustNames: Map<String, String> =
        globals
            .mapIndexed { index, declare ->
                declare.name to "ROT_G_${sanitize(declare.name).uppercase()}_$index"
            }.toMap()
    private val hostTable: List<dev.ma3d.rotlang.HostSignature> =
        options.hostFunctions.distinctBy { it.name }.sortedBy { it.name }
    private val hostIds: Map<String, Int> = hostTable.mapIndexed { index, sig -> sig.name to index }.toMap()
    private val lambdaQueue: MutableList<LambdaUnit> = mutableListOf()
    private var lambdaCounter: Int = 0

    private data class LambdaUnit(
        val rustName: String,
        val displayName: String,
        val lambda: Expr.Lambda,
        val captures: List<String>,
    )

    private enum class BindingKind { LOCAL, BOXED, CAPTURE }

    private data class Binding(
        val rustName: String,
        val kind: BindingKind,
        val captureIndex: Int = -1,
    )

    private inner class Ctx(
        val boxedNames: Set<String>,
        val generator: Boolean = false,
    ) {
        val scopes: MutableList<MutableMap<String, Binding>> = mutableListOf(mutableMapOf())
        var counter: Int = 0
        var tryDepth: Int = 0
        val loopTryDepths: MutableList<Int> = mutableListOf()

        fun fresh(prefix: String): String = "__$prefix${counter++}"

        fun lookup(name: String): Binding? {
            for (scope in scopes.asReversed()) {
                scope[name]?.let { return it }
            }
            return null
        }

        fun declare(
            name: String,
            binding: Binding,
        ) {
            scopes.last()[name] = binding
        }

        fun localName(name: String): String = "v_${sanitize(name)}_${counter++}"

        fun pushScope() {
            scopes += mutableMapOf()
        }

        fun popScope() {
            scopes.removeAt(scopes.size - 1)
        }
    }

    public fun generate(): AotResult {
        diagnostics += AotAnalysis.validate(program)
        if (program.types.isNotEmpty()) {
            warnings +=
                "Type declarations (${program.types.joinToString(", ") { it.name }}) are generated via the " +
                "parser's tagged-map desugaring; that path is not yet execution-verified in AOT."
        }
        val out = StringBuilder()
        out.append(AotRuntime.source)
        out.append("\n// ---- Generated program ----\n\n")
        emitGlobals(out)
        emitInitializer(out)
        for (function in program.functions) {
            emitFunction(out, function)
        }
        var lambdaIndex = 0
        while (lambdaIndex < lambdaQueue.size) {
            emitLambda(out, lambdaQueue[lambdaIndex])
            lambdaIndex++
        }
        emitEntry(out)
        if (diagnostics.isNotEmpty()) {
            return AotResult.Failed(diagnostics.toList())
        }
        return AotResult.Ok(
            AotOutput(
                rustSource = out.toString(),
                cargoToml = if (options.emitCargoToml) AotFfi.cargoToml(options.crateName) else null,
                cHeader = if (options.emitCHeader) AotFfi.cHeader(options.crateName) else null,
                functions = program.functions.map { it.name },
                globals = globals.map { it.name },
                warnings = warnings.toList(),
                hostFunctions = hostTable,
            ),
        )
    }

    private fun emitGlobals(out: StringBuilder) {
        for (declare in globals) {
            val rustName = globalRustNames.getValue(declare.name)
            out.append("// Rotlang global `${declare.name}`\n")
            out.append("thread_local! {\n")
            out.append("    static $rustName: RefCell<Option<Value>> = RefCell::new(None);\n")
            out.append("}\n\n")
        }
    }

    private fun emitInitializer(out: StringBuilder) {
        val boxed = AotAnalysis.capturedNames(program.body, globalNames, functions.keys)
        val ctx = Ctx(boxed)
        out.append("/// Runs top-level declarations and statements (VM initializer parity).\n")
        out.append("pub fn rot_init() -> R {\n")
        for (statement in program.body) {
            if (statement is Stmt.Declare) {
                val init = expr(statement.initializer, ctx, 1)
                val rustName = globalRustNames.getValue(statement.name)
                out.append("    rot_global_set(&$rustName, $init);\n")
            } else {
                emitStatement(out, statement, ctx, 1)
            }
        }
        out.append("    Ok(Value::Unit)\n}\n\n")
    }

    private fun emitFunction(
        out: StringBuilder,
        function: FunctionDecl,
    ) {
        val rustName = functionRustNames.getValue(function.name)
        val boxed = AotAnalysis.capturedNames(function.body, globalNames, functions.keys)
        val generator = containsYield(function.body)
        val ctx = Ctx(boxed, generator)
        out.append("// Rotlang fun ${function.name}(${function.parameters.joinToString(", ") { it.name }})\n")
        out.append("fn $rustName(__caps: &[Cell], __args: &[Value]) -> R {\n")
        emitParameters(out, function.parameters, function.name, isLambda = false, ctx)
        if (generator) {
            // VM parity: generators run eagerly and return the yielded list.
            out.append("    let mut __yielded: Vec<Value> = Vec::new();\n")
        }
        for (statement in function.body) {
            emitStatement(out, statement, ctx, 1)
        }
        out.append(
            if (generator) {
                "    Ok(rot_list(__yielded))\n}\n\n"
            } else {
                "    Ok(Value::Unit)\n}\n\n"
            },
        )
    }

    private fun emitLambda(
        out: StringBuilder,
        unit: LambdaUnit,
    ) {
        val boxed = AotAnalysis.capturedNames(unit.lambda.body, globalNames, functions.keys)
        val generator = containsYield(unit.lambda.body)
        val ctx = Ctx(boxed, generator)
        unit.captures.forEachIndexed { index, name ->
            ctx.declare(name, Binding("", BindingKind.CAPTURE, index))
        }
        out.append("// Rotlang lambda ${unit.displayName} capturing ${unit.captures}\n")
        out.append("fn ${unit.rustName}(__caps: &[Cell], __args: &[Value]) -> R {\n")
        emitParameters(out, unit.lambda.parameters, unit.displayName, isLambda = true, ctx)
        if (generator) {
            out.append("    let mut __yielded: Vec<Value> = Vec::new();\n")
        }
        for (statement in unit.lambda.body) {
            emitStatement(out, statement, ctx, 1)
        }
        out.append(
            if (generator) {
                "    Ok(rot_list(__yielded))\n}\n\n"
            } else {
                "    Ok(Value::Unit)\n}\n\n"
            },
        )
    }

    private fun emitParameters(
        out: StringBuilder,
        parameters: List<Parameter>,
        displayName: String,
        isLambda: Boolean,
        ctx: Ctx,
    ) {
        if (!isLambda) {
            val required = parameters.indexOfLast { it.defaultValue == null } + 1
            out.append(
                "    if __args.len() < $required || __args.len() > ${parameters.size} {\n" +
                    "        return Err(rot_arity(${rustString(displayName)}, ${parameters.size}, __args.len()));\n" +
                    "    }\n",
            )
        }
        parameters.forEachIndexed { index, parameter ->
            val fallback =
                parameter.defaultValue?.let { expr(it, ctx, 1) } ?: "Value::Unit"
            val value = "if __args.len() > $index { __args[$index].clone() } else { $fallback }"
            declareLocal(out, parameter.name, value, ctx, 1)
        }
    }

    /** Declares a local/parameter/catch/loop variable, boxing when captured. */
    private fun declareLocal(
        out: StringBuilder,
        name: String,
        valueExpr: String,
        ctx: Ctx,
        indent: Int,
    ): Binding {
        val rustName = ctx.localName(name)
        val pad = "    ".repeat(indent)
        val binding =
            if (name in ctx.boxedNames) {
                out.append("${pad}let $rustName: Cell = rot_cell($valueExpr);\n")
                Binding(rustName, BindingKind.BOXED)
            } else {
                out.append("${pad}let mut $rustName: Value = $valueExpr;\n")
                Binding(rustName, BindingKind.LOCAL)
            }
        ctx.declare(name, binding)
        return binding
    }

    // Cell reads/writes go through a temp so no RefCell borrow is alive
    // while the surrounding expression runs: `*cell.borrow_mut() =
    // cell.borrow()...` panics ("already borrowed") because the RefMut
    // temporary outlives the RHS, and a bare `cell.borrow().clone()`
    // (even inside a block) keeps a shared borrow for the whole
    // statement, which panics if a call in the same expression mutates
    // the captured variable. Binding the clone to a `let` first drops
    // the Ref at the end of that inner statement.
    private fun readBinding(binding: Binding): String =
        when (binding.kind) {
            BindingKind.LOCAL -> "${binding.rustName}.clone()"
            BindingKind.BOXED -> "{ let __value = ${binding.rustName}.borrow().clone(); __value }"
            BindingKind.CAPTURE ->
                "{ let __value = __caps[${binding.captureIndex}].borrow().clone(); __value }"
        }

    private fun writeBinding(
        binding: Binding,
        valueExpr: String,
    ): String =
        when (binding.kind) {
            BindingKind.LOCAL -> "${binding.rustName} = $valueExpr;"
            BindingKind.BOXED ->
                "{ let __value = $valueExpr; *${binding.rustName}.borrow_mut() = __value; }"
            BindingKind.CAPTURE ->
                "{ let __value = $valueExpr; *__caps[${binding.captureIndex}].borrow_mut() = __value; }"
        }

    private fun emitBlock(
        out: StringBuilder,
        statements: List<Stmt>,
        ctx: Ctx,
        indent: Int,
    ) {
        ctx.pushScope()
        for (statement in statements) {
            emitStatement(out, statement, ctx, indent)
        }
        ctx.popScope()
    }

    // Exhaustive AST dispatch: complexity is the node-type count.
    @Suppress("CyclomaticComplexMethod", "LongMethod") // exhaustive statement dispatch
    private fun emitStatement(
        out: StringBuilder,
        statement: Stmt,
        ctx: Ctx,
        indent: Int,
    ) {
        val pad = "    ".repeat(indent)
        when (statement) {
            is Stmt.Declare -> {
                val init = expr(statement.initializer, ctx, indent)
                declareLocal(out, statement.name, init, ctx, indent)
            }
            is Stmt.Assign -> {
                val value = expr(statement.value, ctx, indent)
                emitAssign(out, statement.name, value, statement.span, ctx, indent)
            }
            is Stmt.AssignIndex -> {
                val index = expr(statement.index, ctx, indent)
                val value = expr(statement.value, ctx, indent)
                val current = readVariable(statement.name, statement.span, ctx)
                val updated =
                    "rot_at(rot_index_set(&($current), &($index), $value), " +
                        "${statement.span.line}, ${statement.span.column})?"
                emitAssign(out, statement.name, updated, statement.span, ctx, indent)
            }
            is Stmt.AssignField -> {
                val value = expr(statement.value, ctx, indent)
                val current = readVariable(statement.name, statement.span, ctx)
                val updated =
                    "rot_at(rot_field_set(&($current), ${rustString(statement.field)}, $value), " +
                        "${statement.span.line}, ${statement.span.column})?"
                emitAssign(out, statement.name, updated, statement.span, ctx, indent)
            }
            is Stmt.Expression -> {
                out.append("$pad${expr(statement.expr, ctx, indent)};\n")
            }
            is Stmt.If -> {
                out.append("${pad}if rot_bool(&(${expr(statement.condition, ctx, indent)}))? {\n")
                emitBlock(out, statement.thenBody, ctx, indent + 1)
                if (statement.elseBody.isNotEmpty()) {
                    out.append("$pad} else {\n")
                    emitBlock(out, statement.elseBody, ctx, indent + 1)
                }
                out.append("$pad}\n")
            }
            is Stmt.While -> {
                out.append("${pad}while rot_bool(&(${expr(statement.condition, ctx, indent)}))? {\n")
                ctx.loopTryDepths += ctx.tryDepth
                emitBlock(out, statement.body, ctx, indent + 1)
                ctx.loopTryDepths.removeAt(ctx.loopTryDepths.size - 1)
                out.append("$pad}\n")
            }
            is Stmt.DoWhile -> {
                val first = ctx.fresh("first")
                out.append("${pad}let mut $first = true;\n")
                out.append(
                    "${pad}while $first || rot_bool(&(${expr(statement.condition, ctx, indent)}))? {\n",
                )
                out.append("$pad    $first = false;\n")
                ctx.loopTryDepths += ctx.tryDepth
                emitBlock(out, statement.body, ctx, indent + 1)
                ctx.loopTryDepths.removeAt(ctx.loopTryDepths.size - 1)
                out.append("$pad}\n")
            }
            is Stmt.For -> {
                val items = ctx.fresh("items")
                val item = ctx.fresh("item")
                val iterable = expr(statement.iterable, ctx, indent)
                out.append("$pad{\n")
                out.append(
                    "$pad    let $items = rot_at(rot_iter_items(&($iterable)), " +
                        "${statement.span.line}, ${statement.span.column})?;\n",
                )
                out.append("$pad    for $item in $items {\n")
                ctx.pushScope()
                declareLocal(out, statement.name, item, ctx, indent + 2)
                ctx.loopTryDepths += ctx.tryDepth
                for (inner in statement.body) {
                    emitStatement(out, inner, ctx, indent + 2)
                }
                ctx.loopTryDepths.removeAt(ctx.loopTryDepths.size - 1)
                ctx.popScope()
                out.append("$pad    }\n$pad}\n")
            }
            is Stmt.Return -> {
                val value =
                    when {
                        // Bare return in a generator ends it with the
                        // values yielded so far (clone: a try closure
                        // borrows __yielded, it cannot move out of it).
                        ctx.generator && statement.value == null ->
                            "rot_list(__yielded.clone())"
                        else -> statement.value?.let { expr(it, ctx, indent) } ?: "Value::Unit"
                    }
                if (ctx.tryDepth > 0) {
                    out.append("${pad}return Ok(RotFlow::Return($value));\n")
                } else {
                    out.append("${pad}return Ok($value);\n")
                }
            }
            is Stmt.Break -> emitLoopJump(out, "Break", "break", statement.span, ctx, indent)
            is Stmt.Continue -> emitLoopJump(out, "Continue", "continue", statement.span, ctx, indent)
            is Stmt.Block -> {
                if (statement.transparent) {
                    for (inner in statement.body) {
                        emitStatement(out, inner, ctx, indent)
                    }
                } else {
                    out.append("$pad{\n")
                    emitBlock(out, statement.body, ctx, indent + 1)
                    out.append("$pad}\n")
                }
            }
            is Stmt.TryCatch -> emitTryCatch(out, statement, ctx, indent)
            is Stmt.Throw -> {
                out.append("${pad}return Err(Thrown(${expr(statement.value, ctx, indent)}));\n")
            }
            is Stmt.Yield -> {
                if (ctx.generator) {
                    out.append("${pad}__yielded.push(${expr(statement.value, ctx, indent)});\n")
                } else {
                    diagnostics +=
                        AotDiagnostic(
                            "'yield' outside a generator function",
                            statement.span,
                        )
                    out.append("${pad}let _ = ${expr(statement.value, ctx, indent)};\n")
                }
            }
            is Stmt.Match -> {
                out.append("$pad${matchExpr(statement.subject, statement.branches, asValue = false, ctx, indent)};\n")
            }
        }
    }

    private fun emitLoopJump(
        out: StringBuilder,
        flowName: String,
        keyword: String,
        span: SourceSpan,
        ctx: Ctx,
        indent: Int,
    ) {
        val pad = "    ".repeat(indent)
        val loopDepth = ctx.loopTryDepths.lastOrNull()
        when {
            loopDepth == null -> {
                diagnostics += AotDiagnostic("'$keyword' outside a loop", span)
                out.append("$pad;\n")
            }
            ctx.tryDepth > loopDepth -> out.append("${pad}return Ok(RotFlow::$flowName);\n")
            else -> out.append("$pad$keyword;\n")
        }
    }

    private fun emitTryCatch(
        out: StringBuilder,
        statement: Stmt.TryCatch,
        ctx: Ctx,
        indent: Int,
    ) {
        val pad = "    ".repeat(indent)
        out.append("${pad}match (|| -> Result<RotFlow, Thrown> {\n")
        ctx.tryDepth++
        emitBlock(out, statement.body, ctx, indent + 1)
        ctx.tryDepth--
        out.append("$pad    Ok(RotFlow::Normal)\n")
        out.append("$pad})() {\n")
        out.append("$pad    Ok(RotFlow::Normal) => {}\n")
        out.append("$pad    Ok(__flow) => {\n")
        if (ctx.tryDepth > 0) {
            out.append("$pad        return Ok(__flow);\n")
        } else {
            out.append("$pad        match __flow {\n")
            out.append("$pad            RotFlow::Return(__value) => return Ok(__value),\n")
            if (ctx.loopTryDepths.isNotEmpty()) {
                out.append("$pad            RotFlow::Break => break,\n")
                out.append("$pad            RotFlow::Continue => continue,\n")
            } else {
                out.append("$pad            RotFlow::Break | RotFlow::Continue => {}\n")
            }
            out.append("$pad            RotFlow::Normal => {}\n")
            out.append("$pad        }\n")
        }
        out.append("$pad    }\n")
        out.append("$pad    Err(__thrown) => {\n")
        ctx.pushScope()
        if (statement.catchName != null) {
            declareLocal(out, statement.catchName, "__thrown.0", ctx, indent + 2)
        } else {
            out.append("$pad        let _ = __thrown;\n")
        }
        for (inner in statement.catchBody) {
            emitStatement(out, inner, ctx, indent + 2)
        }
        ctx.popScope()
        out.append("$pad    }\n")
        out.append("$pad}\n")
    }

    private fun emitAssign(
        out: StringBuilder,
        name: String,
        valueExpr: String,
        span: SourceSpan,
        ctx: Ctx,
        indent: Int,
    ) {
        val pad = "    ".repeat(indent)
        val binding = ctx.lookup(name)
        when {
            binding != null -> out.append("$pad${writeBinding(binding, valueExpr)}\n")
            name in globalNames ->
                out.append("${pad}rot_global_set(&${globalRustNames.getValue(name)}, $valueExpr);\n")
            else -> {
                diagnostics += AotDiagnostic("assignment to unknown variable '$name'", span)
                out.append("${pad}let _ = $valueExpr;\n")
            }
        }
    }

    private fun readVariable(
        name: String,
        span: SourceSpan,
        ctx: Ctx,
    ): String {
        ctx.lookup(name)?.let { return readBinding(it) }
        if (name in globalNames) {
            return "rot_global_get(&${globalRustNames.getValue(name)}, ${rustString(name)})?"
        }
        if (name in functions) {
            return "rot_fn_value(${rustString(name)}, ${functionRustNames.getValue(name)}, vec![])"
        }
        if (name in AotRuntime.supportedBuiltins) {
            return "rot_builtin_value(${rustString(name)})"
        }
        diagnostics +=
            AotDiagnostic(
                "unknown variable '$name' (host functions are callable, not values, in AOT)",
                span,
            )
        return "Value::Unit"
    }

    private fun at(
        call: String,
        span: SourceSpan,
    ): String = "rot_at($call, ${span.line}, ${span.column})?"

    private fun expr(
        expr: Expr,
        ctx: Ctx,
        indent: Int,
    ): String =
        when (expr) {
            is Expr.Literal -> literal(expr.value, expr.span)
            is Expr.Variable -> readVariable(expr.name, expr.span, ctx)
            is Expr.ListLiteral -> listLiteral(expr, ctx, indent)
            is Expr.Spread -> {
                diagnostics += AotDiagnostic("spread outside a list/map literal", expr.span)
                expr(expr.expr, ctx, indent)
            }
            is Expr.MapLiteral -> mapLiteral(expr, ctx, indent)
            is Expr.Range ->
                at(
                    "rot_range_list(&(${expr(expr.start, ctx, indent)}), " +
                        "&(${expr(expr.end, ctx, indent)}), ${expr.inclusive})",
                    expr.span,
                )
            is Expr.Unary -> {
                val operand = expr(expr.operand, ctx, indent)
                val helper =
                    when (expr.op) {
                        UnaryOp.NEG -> "rot_neg"
                        UnaryOp.NOT -> "rot_not"
                        UnaryOp.BIT_NOT -> "rot_bit_not"
                    }
                at("$helper(&($operand))", expr.span)
            }
            is Expr.Binary -> binary(expr, ctx, indent)
            is Expr.Call -> call(expr, ctx, indent)
            is Expr.CallValue -> {
                if (expr.argumentNames.any { it != null }) {
                    diagnostics +=
                        AotDiagnostic(
                            "named arguments on closure calls are not supported by the AOT prototype yet",
                            expr.span,
                        )
                }
                val callee = expr(expr.callee, ctx, indent)
                val args = expr.arguments.joinToString(", ") { expr(it, ctx, indent) }
                at("rot_call(&($callee), &[$args])", expr.span)
            }
            is Expr.Index ->
                at(
                    "rot_index(&(${expr(expr.target, ctx, indent)}), &(${expr(expr.index, ctx, indent)}))",
                    expr.span,
                )
            is Expr.Field ->
                at(
                    "rot_field(&(${expr(expr.target, ctx, indent)}), ${rustString(expr.name)})",
                    expr.span,
                )
            is Expr.SafeField ->
                at(
                    "rot_safe_field(&(${expr(expr.target, ctx, indent)}), ${rustString(expr.name)})",
                    expr.span,
                )
            is Expr.SafeIndex ->
                at(
                    "rot_safe_index(&(${expr(expr.target, ctx, indent)}), &(${expr(expr.index, ctx, indent)}))",
                    expr.span,
                )
            is Expr.Ternary ->
                "(if rot_bool(&(${expr(expr.condition, ctx, indent)}))? " +
                    "{ ${expr(expr.thenExpr, ctx, indent)} } else { ${expr(expr.elseExpr, ctx, indent)} })"
            is Expr.Elvis -> {
                val temp = ctx.fresh("elvis")
                "(match ${expr(expr.left, ctx, indent)} { Value::Null => ${expr(expr.right, ctx, indent)}, " +
                    "$temp => $temp })"
            }
            is Expr.IsType -> {
                val target = expr(expr.target, ctx, indent)
                val tests =
                    AotAnalysis.isTypeNames(expr.type).joinToString(" || ") { typeName ->
                        "rot_is_type(&($target), ${rustString(typeName)})"
                    }
                "Value::Bool($tests)"
            }
            is Expr.Lambda -> lambdaValue(expr, ctx)
            is Expr.Match -> matchExpr(expr.subject, expr.branches, asValue = true, ctx, indent)
        }

    private fun binary(
        expr: Expr.Binary,
        ctx: Ctx,
        indent: Int,
    ): String {
        val left = expr(expr.left, ctx, indent)
        val right = expr(expr.right, ctx, indent)
        return when (expr.op) {
            BinaryOp.AND ->
                "(if rot_bool(&($left))? { Value::Bool(rot_bool(&($right))?) } else { Value::Bool(false) })"
            BinaryOp.OR ->
                "(if rot_bool(&($left))? { Value::Bool(true) } else { Value::Bool(rot_bool(&($right))?) })"
            BinaryOp.EQ -> "Value::Bool(rot_deep_eq(&($left), &($right)))"
            BinaryOp.NE -> "Value::Bool(!rot_deep_eq(&($left), &($right)))"
            BinaryOp.LT, BinaryOp.LE, BinaryOp.GT, BinaryOp.GE -> {
                val symbol =
                    when (expr.op) {
                        BinaryOp.LT -> "<"
                        BinaryOp.LE -> "<="
                        BinaryOp.GT -> ">"
                        else -> ">="
                    }
                at("rot_order(${rustString(symbol)}, &($left), &($right))", expr.span)
            }
            BinaryOp.IN -> at("rot_contains(&($right), &($left))", expr.span)
            else -> {
                val symbol =
                    when (expr.op) {
                        BinaryOp.ADD -> "+"
                        BinaryOp.SUB -> "-"
                        BinaryOp.MUL -> "*"
                        BinaryOp.DIV -> "/"
                        BinaryOp.MOD -> "%"
                        BinaryOp.POW -> "**"
                        BinaryOp.BIT_AND -> "&"
                        BinaryOp.BIT_OR -> "|"
                        BinaryOp.BIT_XOR -> "^"
                        BinaryOp.SHL -> "<<"
                        BinaryOp.SHR -> ">>"
                        else -> "?"
                    }
                at("rot_arith(${rustString(symbol)}, &($left), &($right))", expr.span)
            }
        }
    }

    private fun call(
        expr: Expr.Call,
        ctx: Ctx,
        indent: Int,
    ): String {
        val binding = ctx.lookup(expr.name)
        if (binding != null || expr.name in globalNames) {
            if (expr.argumentNames.any { it != null }) {
                diagnostics +=
                    AotDiagnostic(
                        "named arguments on closure calls are not supported by the AOT prototype yet",
                        expr.span,
                    )
            }
            val callee = readVariable(expr.name, expr.span, ctx)
            val args = expr.arguments.joinToString(", ") { expr(it, ctx, indent) }
            return at("rot_call(&($callee), &[$args])", expr.span)
        }
        val function = functions[expr.name]
        if (function != null) {
            val args = directCallArgs(function, expr, ctx, indent)
            return at("${functionRustNames.getValue(expr.name)}(&[], &[$args])", expr.span)
        }
        val hostId = hostIds[expr.name]
        if (hostId != null) {
            if (expr.argumentNames.any { it != null }) {
                diagnostics +=
                    AotDiagnostic(
                        "named arguments on host calls are not supported by the AOT bridge yet",
                        expr.span,
                    )
            }
            val args = expr.arguments.joinToString(", ") { expr(it, ctx, indent) }
            return at("rot_host_call($hostId, &[$args])", expr.span)
        }
        if (expr.name in AotRuntime.supportedBuiltins) {
            if (expr.argumentNames.any { it != null }) {
                diagnostics +=
                    AotDiagnostic(
                        "named arguments on builtin calls are not supported by the AOT prototype yet",
                        expr.span,
                    )
            }
            val args = expr.arguments.joinToString(", ") { expr(it, ctx, indent) }
            return at("rot_builtin(${rustString(expr.name)}, &[$args])", expr.span)
        }
        diagnostics +=
            AotDiagnostic(
                "unknown function '${expr.name}' (declare it in AotOptions.hostFunctions to use the host bridge)",
                expr.span,
            )
        expr.arguments.forEach { expr(it, ctx, indent) }
        return "Value::Unit"
    }

    /**
     * Argument list for a direct call. Positional prefixes pass through and
     * the callee fills defaults; named arguments expand to the full list,
     * evaluating default expressions at the call site (only when they do
     * not reference parameters or shadowed locals).
     */
    private fun directCallArgs(
        function: FunctionDecl,
        expr: Expr.Call,
        ctx: Ctx,
        indent: Int,
    ): String {
        val names = expr.argumentNames
        if (names.isEmpty() || names.all { it == null }) {
            return expr.arguments.joinToString(", ") { expr(it, ctx, indent) }
        }
        val provided = mutableMapOf<String, Expr>()
        var positional = 0
        expr.arguments.forEachIndexed { index, argument ->
            val name = names.getOrNull(index)
            if (name == null) {
                function.parameters.getOrNull(positional)?.let { provided[it.name] = argument }
                positional++
            } else {
                provided[name] = argument
            }
        }
        val parameterNames = function.parameters.map { it.name }.toSet()
        return function.parameters.joinToString(", ") { parameter ->
            val argument = provided[parameter.name]
            when {
                argument != null -> expr(argument, ctx, indent)
                parameter.defaultValue != null -> {
                    val free = AotAnalysis.expressionFree(parameter.defaultValue, emptySet())
                    if (free.any { it in parameterNames || ctx.lookup(it) != null }) {
                        diagnostics +=
                            AotDiagnostic(
                                "default value of '${parameter.name}' in '${function.name}' references " +
                                    "a parameter or shadowed local; named-argument call not supported yet",
                                expr.span,
                            )
                        "Value::Unit"
                    } else {
                        expr(parameter.defaultValue, ctx, indent)
                    }
                }
                else -> {
                    diagnostics +=
                        AotDiagnostic(
                            "missing argument '${parameter.name}' in call to '${function.name}'",
                            expr.span,
                        )
                    "Value::Unit"
                }
            }
        }
    }

    private fun lambdaValue(
        lambda: Expr.Lambda,
        ctx: Ctx,
    ): String {
        val captures = AotAnalysis.lambdaCaptures(lambda, globalNames, functions.keys)
        val index = lambdaCounter++
        val unit = LambdaUnit("rot_lambda_$index", "\$lambda$index", lambda, captures)
        lambdaQueue += unit
        val cells =
            captures.joinToString(", ") { name ->
                when (val binding = ctx.lookup(name)) {
                    null -> {
                        diagnostics +=
                            AotDiagnostic(
                                "closure captures '$name', which is not a local in scope here",
                                lambda.span,
                            )
                        "rot_cell(Value::Unit)"
                    }
                    else ->
                        when (binding.kind) {
                            BindingKind.BOXED -> "${binding.rustName}.clone()"
                            BindingKind.CAPTURE -> "__caps[${binding.captureIndex}].clone()"
                            BindingKind.LOCAL -> {
                                diagnostics +=
                                    AotDiagnostic(
                                        "closure captures unboxed local '$name' (codegen bug)",
                                        lambda.span,
                                    )
                                "rot_cell(${binding.rustName}.clone())"
                            }
                        }
                }
            }
        return "rot_fn_value(${rustString(unit.displayName)}, ${unit.rustName}, vec![$cells])"
    }

    private fun listLiteral(
        expr: Expr.ListLiteral,
        ctx: Ctx,
        indent: Int,
    ): String {
        if (expr.elements.none { it is Expr.Spread }) {
            val items = expr.elements.joinToString(", ") { expr(it, ctx, indent) }
            return "rot_list(vec![$items])"
        }
        val pad = "    ".repeat(indent)
        val builder = ctx.fresh("list")
        val out = StringBuilder("{\n")
        out.append("$pad    let mut $builder: Vec<Value> = Vec::new();\n")
        for (element in expr.elements) {
            if (element is Expr.Spread) {
                out.append(
                    "$pad    rot_list_extend(&mut $builder, &(${expr(element.expr, ctx, indent + 1)}))?;\n",
                )
            } else {
                out.append("$pad    $builder.push(${expr(element, ctx, indent + 1)});\n")
            }
        }
        out.append("$pad    rot_list($builder)\n$pad}")
        return out.toString()
    }

    private fun mapLiteral(
        expr: Expr.MapLiteral,
        ctx: Ctx,
        indent: Int,
    ): String {
        val pad = "    ".repeat(indent)
        val builder = ctx.fresh("map")
        val out = StringBuilder("{\n")
        out.append("$pad    let mut $builder: Vec<(Rc<str>, Value)> = Vec::new();\n")
        for (entry in expr.entries) {
            val value = entry.value
            when {
                value is Expr.Spread ->
                    out.append(
                        "$pad    rot_map_merge_vec(&mut $builder, &(${expr(value.expr, ctx, indent + 1)}))?;\n",
                    )
                entry.key != null ->
                    out.append(
                        "$pad    rot_map_put_vec(&mut $builder, ${rustString(entry.key)}, " +
                            "${expr(value, ctx, indent + 1)});\n",
                    )
                entry.keyExpr != null ->
                    out.append(
                        "$pad    rot_map_put_value(&mut $builder, &(${expr(entry.keyExpr, ctx, indent + 1)}), " +
                            "${expr(value, ctx, indent + 1)})?;\n",
                    )
                else ->
                    diagnostics += AotDiagnostic("map entry without a key", entry.span)
            }
        }
        out.append("$pad    rot_map($builder)\n$pad}")
        return out.toString()
    }

    private fun matchExpr(
        subject: Expr,
        branches: List<Expr.MatchBranch>,
        asValue: Boolean,
        ctx: Ctx,
        indent: Int,
    ): String {
        val pad = "    ".repeat(indent)
        val subjectName = ctx.fresh("subject")
        val out = StringBuilder("{\n")
        out.append("$pad    let $subjectName = ${expr(subject, ctx, indent + 1)};\n")
        out.append(matchChain(branches, 0, subjectName, asValue, ctx, indent + 1))
        out.append("\n$pad}")
        return out.toString()
    }

    private fun matchChain(
        branches: List<Expr.MatchBranch>,
        index: Int,
        subjectName: String,
        asValue: Boolean,
        ctx: Ctx,
        indent: Int,
    ): String {
        val pad = "    ".repeat(indent)
        if (index >= branches.size) {
            return "${pad}return Err(Thrown(rot_str(\"match failed: no branch matched the subject\")))"
        }
        val branch = branches[index]
        val condition = patternCondition(branch.pattern, subjectName)
        val out = StringBuilder()
        out.append("${pad}if $condition {\n")
        ctx.pushScope()
        val binding = branch.pattern as? Pattern.Binding
        if (binding != null) {
            declareLocal(out, binding.name, "$subjectName.clone()", ctx, indent + 1)
        }
        val guard = branch.guard?.let { expr(it, ctx, indent + 1) }
        val bodyIndent = if (guard != null) indent + 2 else indent + 1
        val branchBody = StringBuilder()
        if (branch.value != null) {
            val value = expr(branch.value, ctx, bodyIndent)
            if (asValue) {
                branchBody.append("${"    ".repeat(bodyIndent)}$value\n")
            } else {
                branchBody.append("${"    ".repeat(bodyIndent)}let _ = $value;\n")
                branchBody.append("${"    ".repeat(bodyIndent)}Value::Unit\n")
            }
        } else {
            for (inner in branch.body) {
                emitStatement(branchBody, inner, ctx, bodyIndent)
            }
            branchBody.append("${"    ".repeat(bodyIndent)}Value::Unit\n")
        }
        ctx.popScope()
        if (guard != null) {
            out.append("$pad    if rot_bool(&($guard))? {\n")
            out.append(branchBody)
            out.append("$pad    } else {\n")
            out.append(matchChain(branches, index + 1, subjectName, asValue, ctx, indent + 2))
            out.append("\n$pad    }\n")
        } else {
            out.append(branchBody)
        }
        out.append("$pad} else {\n")
        out.append(matchChain(branches, index + 1, subjectName, asValue, ctx, indent + 1))
        out.append("\n$pad}")
        return out.toString()
    }

    private fun patternCondition(
        pattern: Pattern,
        subjectName: String,
    ): String =
        when (pattern) {
            is Pattern.Literal -> "rot_deep_eq(&$subjectName, &(${literal(pattern.value, pattern.span)}))"
            is Pattern.Range -> {
                val endTest = if (pattern.inclusive) "<= ${pattern.end}" else "< ${pattern.end}"
                "(match &$subjectName { Value::Int(__n) => *__n >= ${pattern.start} && *__n $endTest, " +
                    "_ => false })"
            }
            is Pattern.Wildcard -> "true"
            is Pattern.Binding ->
                pattern.type?.let { type ->
                    AotAnalysis.isTypeNames(type).joinToString(" || ") { typeName ->
                        "rot_is_type(&$subjectName, ${rustString(typeName)})"
                    }
                } ?: "true"
            is Pattern.TypePattern ->
                AotAnalysis.isTypeNames(pattern.type).joinToString(" || ") { typeName ->
                    "rot_is_type(&$subjectName, ${rustString(typeName)})"
                }
            is Pattern.Or ->
                pattern.alternatives.joinToString(" || ") { alternative ->
                    "(${patternCondition(alternative, subjectName)})"
                }
        }

    private fun literal(
        value: RotValue,
        span: SourceSpan,
    ): String =
        when (value) {
            is RotValue.IntValue -> "Value::Int(${value.value})"
            is RotValue.FloatValue ->
                when {
                    value.value.isNaN() -> "Value::Float(f64::NAN)"
                    value.value == Double.POSITIVE_INFINITY -> "Value::Float(f64::INFINITY)"
                    value.value == Double.NEGATIVE_INFINITY -> "Value::Float(f64::NEG_INFINITY)"
                    else -> {
                        val text = value.value.toString()
                        val rustText =
                            if (text.any { it == '.' || it == 'E' || it == 'e' }) text else "$text.0"
                        "Value::Float($rustText)"
                    }
                }
            is RotValue.BoolValue -> "Value::Bool(${value.value})"
            is RotValue.StringValue -> "rot_str(${rustString(value.value)})"
            RotValue.UnitValue -> "Value::Unit"
            RotValue.NullValue -> "Value::Null"
            is RotValue.ListValue ->
                "rot_list(vec![${value.values.joinToString(", ") { literal(it, span) }}])"
            is RotValue.MapValue -> {
                val entries =
                    value.entries.entries.joinToString(", ") { (key, entryValue) ->
                        "(Rc::from(${rustString(key)}), ${literal(entryValue, span)})"
                    }
                "rot_map(vec![$entries])"
            }
            is RotValue.FunctionValue -> {
                diagnostics +=
                    AotDiagnostic("function literal '${value.functionName}' cannot be generated", span)
                "Value::Unit"
            }
        }

    private fun emitEntry(out: StringBuilder) {
        val hasMain = "main" in functions
        if (hasMain) {
            out.append("/// Calls the Rotlang `main()` function (initializer must run first).\n")
            out.append("pub fn rot_entry_main() -> R {\n")
            out.append("    ${functionRustNames.getValue("main")}(&[], &[])\n")
            out.append("}\n\n")
        } else if (options.entry == AotEntry.INITIALIZER_AND_MAIN) {
            warnings += "No `main()` function: the generated binary runs only the initializer."
        }
        out.append(AotFfi.ffiSource(hasMain, hostTable.map { it.name }))
        when (options.entry) {
            AotEntry.LIBRARY -> Unit
            AotEntry.INITIALIZER_ONLY, AotEntry.INITIALIZER_AND_MAIN -> {
                out.append("\nfn main() {\n")
                out.append("    let result = rot_init()")
                if (options.entry == AotEntry.INITIALIZER_AND_MAIN && hasMain) {
                    out.append(".and_then(|_| rot_entry_main())")
                }
                out.append(";\n")
                out.append("    match result {\n")
                if (options.entry == AotEntry.INITIALIZER_AND_MAIN && hasMain) {
                    out.append("        Ok(Value::Unit) => {}\n")
                    out.append("        Ok(value) => println!(\"{}\", rot_render(&value)),\n")
                } else {
                    out.append("        Ok(_) => {}\n")
                }
                out.append("        Err(thrown) => {\n")
                out.append("            eprintln!(\"uncaught: {}\", rot_render(&thrown.0));\n")
                out.append("            std::process::exit(1);\n")
                out.append("        }\n")
                out.append("    }\n")
                out.append("}\n")
            }
        }
    }

    private companion object {
        fun sanitize(name: String): String {
            val cleaned =
                name
                    .map { ch -> if (ch.isLetterOrDigit() || ch == '_') ch else '_' }
                    .joinToString("")
            return if (cleaned.isEmpty() || cleaned.first().isDigit()) "_$cleaned" else cleaned
        }

        /** Rust string literal for arbitrary text (UTF-8 kept, controls escaped). */
        fun rustString(text: String): String {
            val out = StringBuilder("\"")
            for (ch in text) {
                when (ch) {
                    '"' -> out.append("\\\"")
                    '\\' -> out.append("\\\\")
                    '\n' -> out.append("\\n")
                    '\r' -> out.append("\\r")
                    '\t' -> out.append("\\t")
                    else ->
                        if (ch.code < 0x20 || ch.code == 0x7f) {
                            out.append("\\u{${ch.code.toString(16)}}")
                        } else {
                            out.append(ch)
                        }
                }
            }
            return out.append('"').toString()
        }
    }
}
