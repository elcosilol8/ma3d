package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.RotJson
import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.RotValues

/**
 * AST-based Rotlang formatter. Unlike the token formatter in [RotlangFormatter]
 * it normalises structure (parentheses by precedence, branch layout, type
 * annotations) and is idempotent: formatting formatted output changes nothing,
 * and the output reparses to a structurally equal program. Comments are not
 * preserved (they are not part of the AST).
 */
public object AstFormatter {
    public data class Options(
        public val indent: String = "    ",
        public val maxLineLength: Int = 100,
    )

    /** Formats [source]; null when it does not parse. */
    public fun formatSource(
        source: String,
        options: Options = Options(),
    ): String? {
        val lexed = Lexer(source).tokenize()
        if (lexed.errors.isNotEmpty()) return null
        val program =
            when (val parsed = Parser(lexed.tokens).parseProgram()) {
                is ParseResult.Ok -> parsed.program
                is ParseResult.Failed -> return null
            }
        return format(program, options)
    }

    public fun format(
        program: Program,
        options: Options = Options(),
    ): String {
        val printer = Printer(options)
        return printer.printProgram(program)
    }

    private class Printer(
        private val options: Options,
    ) {
        fun printProgram(program: Program): String {
            val parts = mutableListOf<String>()
            for (import in program.imports) {
                parts +=
                    when {
                        import.alias != null ->
                            "import ${RotJson.quote(import.module)} as ${import.alias}"
                        import.names != null ->
                            "import { ${import.names.joinToString(", ")} } from " +
                                RotJson.quote(import.module)
                        else -> "import ${RotJson.quote(import.module)}"
                    }
            }
            for (function in program.functions) {
                parts += printFunction(function)
            }
            if (program.body.isNotEmpty()) {
                parts += printStatements(program.body, 0)
            }
            val text = parts.filter { it.isNotBlank() }.joinToString("\n\n")
            return if (text.isEmpty()) "" else text + "\n"
        }

        private fun indent(level: Int): String = options.indent.repeat(level)

        private fun printFunction(function: FunctionDecl): String {
            val out = StringBuilder()
            if (function.exported) out.append("export ")
            out.append("fn ").append(name(function.name))
            if (function.typeParameters.isNotEmpty()) {
                out.append("<").append(function.typeParameters.joinToString(", ")).append(">")
            }
            out.append("(").append(printParameters(function.parameters)).append(")")
            function.richReturnType?.let { out.append(" -> ").append(it.render()) }
            out.append(" {\n")
            out.append(printStatements(function.body, 1))
            if (function.body.isNotEmpty()) out.append("\n")
            out.append("}")
            return out.toString()
        }

        private fun printParameters(parameters: List<Parameter>): String =
            parameters.joinToString(", ") { parameter ->
                buildString {
                    append(name(parameter.name))
                    parameter.richType?.let { append(": ").append(it.render()) }
                    parameter.defaultValue?.let { append(" = ").append(expr(it, 0, 0)) }
                }
            }

        private fun printStatements(
            statements: List<Stmt>,
            level: Int,
        ): String = statements.joinToString("\n") { printStatement(it, level) }

        private fun printBlock(
            statements: List<Stmt>,
            level: Int,
        ): String {
            if (statements.isEmpty()) return "{}"
            return "{\n" + printStatements(statements, level + 1) + "\n" + indent(level) + "}"
        }

        private fun printStatement(
            statement: Stmt,
            level: Int,
        ): String {
            val pad = indent(level)
            return pad +
                when (statement) {
                    is Stmt.Declare ->
                        buildString {
                            if (statement.exported) append("export ")
                            append(if (statement.mutable) "var " else "let ")
                            append(name(statement.name))
                            statement.richType?.let { append(": ").append(it.render()) }
                            append(" = ").append(expr(statement.initializer, 0, level))
                        }
                    is Stmt.Assign -> "${name(statement.name)} = ${expr(statement.value, 0, level)}"
                    is Stmt.AssignIndex ->
                        "${name(statement.name)}[${expr(statement.index, 0, level)}] = " +
                            expr(statement.value, 0, level)
                    is Stmt.AssignField ->
                        "${name(statement.name)}.${statement.field} = ${expr(statement.value, 0, level)}"
                    is Stmt.Expression -> expr(statement.expr, 0, level)
                    is Stmt.If ->
                        buildString {
                            append("if ").append(expr(statement.condition, 0, level)).append(" ")
                            append(printBlock(statement.thenBody, level))
                            if (statement.elseBody.isNotEmpty()) {
                                append(" else ")
                                val single = statement.elseBody.singleOrNull()
                                if (single is Stmt.If) {
                                    append(printStatement(single, level).trimStart())
                                } else {
                                    append(printBlock(statement.elseBody, level))
                                }
                            }
                        }
                    is Stmt.While ->
                        "while ${expr(statement.condition, 0, level)} ${printBlock(statement.body, level)}"
                    is Stmt.DoWhile ->
                        "do ${printBlock(statement.body, level)} while ${expr(statement.condition, 0, level)}"
                    is Stmt.For ->
                        "for ${name(statement.name)} in ${expr(statement.iterable, 0, level)} " +
                            printBlock(statement.body, level)
                    is Stmt.Return ->
                        "return" + (statement.value?.let { " " + expr(it, 0, level) } ?: "")
                    is Stmt.Break -> "break"
                    is Stmt.Continue -> "continue"
                    is Stmt.Block -> printBlock(statement.body, level)
                    is Stmt.TryCatch ->
                        buildString {
                            append("try ").append(printBlock(statement.body, level))
                            append(" catch")
                            statement.catchName?.let { append(" (").append(name(it)).append(")") }
                            append(" ").append(printBlock(statement.catchBody, level))
                        }
                    is Stmt.Throw -> "throw ${expr(statement.value, 0, level)}"
                    is Stmt.Yield -> "yield ${expr(statement.value, 0, level)}"
                    is Stmt.Match -> printMatch(statement.subject, statement.branches, level)
                }
        }

        private fun printMatch(
            subject: Expr,
            branches: List<Expr.MatchBranch>,
            level: Int,
        ): String {
            val out = StringBuilder()
            out.append("match ").append(expr(subject, 0, level)).append(" {\n")
            for (branch in branches) {
                out.append(indent(level + 1)).append(pattern(branch.pattern))
                branch.guard?.let { out.append(" if ").append(expr(it, 0, level + 1)) }
                out.append(" -> ")
                if (branch.value != null) {
                    out.append(expr(branch.value, 0, level + 1))
                } else {
                    out.append(printBlock(branch.body, level + 1))
                }
                out.append("\n")
            }
            out.append(indent(level)).append("}")
            return out.toString()
        }

        private fun pattern(pattern: Pattern): String =
            when (pattern) {
                is Pattern.Literal -> literal(pattern.value)
                is Pattern.Range ->
                    "${pattern.start}..${if (pattern.inclusive) "" else "<"}${pattern.end}"
                is Pattern.Wildcard -> "_"
                is Pattern.Binding ->
                    name(pattern.name) +
                        (pattern.type?.let { " is ${it.render()}" } ?: "")
                is Pattern.TypePattern -> "is ${pattern.type.render()}"
                is Pattern.Or -> pattern.alternatives.joinToString(" | ") { pattern(it) }
            }

        private fun name(raw: String): String = raw.replace("$", "_").replace("::", "_")

        private fun literal(value: RotValue): String =
            when (value) {
                is RotValue.IntValue -> value.value.toString()
                is RotValue.FloatValue -> RotValues.renderFloat(value.value)
                is RotValue.BoolValue -> value.value.toString()
                is RotValue.StringValue -> RotJson.quote(value.value)
                RotValue.NullValue -> "null"
                RotValue.UnitValue -> "unit"
                is RotValue.ListValue ->
                    value.values.joinToString(", ", "[", "]") { literal(it) }
                is RotValue.MapValue ->
                    value.entries.entries.joinToString(", ", "{", "}") { (k, v) ->
                        "${RotJson.quote(k)}: ${literal(v)}"
                    }
                is RotValue.FunctionValue -> name(value.functionName)
            }

        /** Precedence levels; higher binds tighter. */
        private fun precedence(expr: Expr): Int =
            when (expr) {
                is Expr.Range -> 1
                is Expr.Ternary -> 2
                is Expr.Elvis -> 3
                is Expr.Binary ->
                    when (expr.op) {
                        BinaryOp.OR -> 4
                        BinaryOp.AND -> 5
                        BinaryOp.BIT_OR -> 6
                        BinaryOp.BIT_XOR -> 7
                        BinaryOp.BIT_AND -> 8
                        BinaryOp.EQ, BinaryOp.NE -> 9
                        BinaryOp.LT, BinaryOp.LE, BinaryOp.GT, BinaryOp.GE, BinaryOp.IN -> 10
                        BinaryOp.SHL, BinaryOp.SHR -> 11
                        BinaryOp.ADD, BinaryOp.SUB -> 12
                        BinaryOp.MUL, BinaryOp.DIV, BinaryOp.MOD -> 13
                        BinaryOp.POW -> 14
                    }
                is Expr.IsType -> 10
                is Expr.Unary -> 15
                else -> 16
            }

        private fun binarySymbol(op: BinaryOp): String =
            when (op) {
                BinaryOp.ADD -> "+"
                BinaryOp.SUB -> "-"
                BinaryOp.MUL -> "*"
                BinaryOp.DIV -> "/"
                BinaryOp.MOD -> "%"
                BinaryOp.POW -> "**"
                BinaryOp.EQ -> "=="
                BinaryOp.NE -> "!="
                BinaryOp.LT -> "<"
                BinaryOp.LE -> "<="
                BinaryOp.GT -> ">"
                BinaryOp.GE -> ">="
                BinaryOp.AND -> "&&"
                BinaryOp.OR -> "||"
                BinaryOp.BIT_AND -> "&"
                BinaryOp.BIT_OR -> "|"
                BinaryOp.BIT_XOR -> "^"
                BinaryOp.SHL -> "<<"
                BinaryOp.SHR -> ">>"
                BinaryOp.IN -> "in"
            }

        fun expr(
            expr: Expr,
            parentPrecedence: Int,
            level: Int,
        ): String {
            val text =
                when (expr) {
                    is Expr.Literal -> literal(expr.value)
                    is Expr.Variable -> name(expr.name)
                    is Expr.ListLiteral -> printList(expr, level)
                    is Expr.Spread -> "...${expr(expr.expr, 0, level)}"
                    is Expr.MapLiteral -> printMap(expr, level)
                    is Expr.Range ->
                        "${expr(expr.start, 2, level)}..${if (expr.inclusive) "" else "<"}" +
                            expr(expr.end, 2, level)
                    is Expr.Unary -> {
                        val symbol =
                            when (expr.op) {
                                UnaryOp.NEG -> "-"
                                UnaryOp.NOT -> "!"
                                UnaryOp.BIT_NOT -> "~"
                            }
                        symbol + expr(expr.operand, 15, level)
                    }
                    is Expr.Binary -> {
                        val prec = precedence(expr)
                        val rightPrecedence = if (expr.op == BinaryOp.POW) prec else prec + 1
                        "${expr(expr.left, prec, level)} ${binarySymbol(expr.op)} " +
                            expr(expr.right, rightPrecedence, level)
                    }
                    is Expr.Call -> {
                        val args =
                            expr.arguments.mapIndexed { index, argument ->
                                val argName = expr.argumentNames.getOrNull(index)
                                (if (argName != null) "$argName = " else "") + expr(argument, 0, level)
                            }
                        "${name(expr.name)}(${args.joinToString(", ")})"
                    }
                    is Expr.CallValue -> {
                        val callee =
                            if (expr.callee is Expr.Lambda) {
                                "(${expr(expr.callee, 0, level)})"
                            } else {
                                expr(expr.callee, 16, level)
                            }
                        "$callee(${expr.arguments.joinToString(", ") { expr(it, 0, level) }})"
                    }
                    is Expr.Index -> "${expr(expr.target, 16, level)}[${expr(expr.index, 0, level)}]"
                    is Expr.SafeIndex ->
                        "${expr(expr.target, 16, level)}?.[${expr(expr.index, 0, level)}]"
                    is Expr.Field -> "${expr(expr.target, 16, level)}.${expr.name}"
                    is Expr.SafeField -> "${expr(expr.target, 16, level)}?.${expr.name}"
                    is Expr.Ternary ->
                        "${expr(expr.condition, 3, level)} ? ${expr(expr.thenExpr, 0, level)} : " +
                            expr(expr.elseExpr, 0, level)
                    is Expr.Elvis -> "${expr(expr.left, 4, level)} ?: ${expr(expr.right, 3, level)}"
                    is Expr.IsType -> "${expr(expr.target, 11, level)} is ${expr.type.render()}"
                    is Expr.Lambda -> printLambda(expr, level)
                    is Expr.Match -> printMatch(expr.subject, expr.branches, level)
                }
            return if (precedence(expr) < parentPrecedence) "($text)" else text
        }

        private fun printList(
            expr: Expr.ListLiteral,
            level: Int,
        ): String {
            if (expr.elements.isEmpty()) return "[]"
            val inline =
                expr.elements.joinToString(", ", "[", "]") { element ->
                    if (element is Expr.Spread) {
                        "...${expr(element.expr, 0, level)}"
                    } else {
                        expr(element, 0, level)
                    }
                }
            if (inline.length <= options.maxLineLength && !inline.contains('\n')) return inline
            val out = StringBuilder("[\n")
            for (element in expr.elements) {
                out.append(indent(level + 1))
                if (element is Expr.Spread) {
                    out.append("...").append(expr(element.expr, 0, level + 1))
                } else {
                    out.append(expr(element, 0, level + 1))
                }
                out.append(",\n")
            }
            out.append(indent(level)).append("]")
            return out.toString()
        }

        private fun printMap(
            expr: Expr.MapLiteral,
            level: Int,
        ): String {
            if (expr.entries.isEmpty()) return "{}"

            fun entryText(
                entry: Expr.MapEntry,
                entryLevel: Int,
            ): String =
                when {
                    entry.value is Expr.Spread -> "...${expr(entry.value.expr, 0, entryLevel)}"
                    entry.key != null ->
                        "${RotJson.quote(entry.key)}: ${expr(entry.value, 0, entryLevel)}"
                    else -> "[${expr(entry.keyExpr!!, 0, entryLevel)}]: ${expr(entry.value, 0, entryLevel)}"
                }
            val inline = expr.entries.joinToString(", ", "{", "}") { entryText(it, level) }
            if (inline.length <= options.maxLineLength && !inline.contains('\n')) return inline
            val out = StringBuilder("{\n")
            for (entry in expr.entries) {
                out.append(indent(level + 1)).append(entryText(entry, level + 1)).append(",\n")
            }
            out.append(indent(level)).append("}")
            return out.toString()
        }

        private fun printLambda(
            expr: Expr.Lambda,
            level: Int,
        ): String {
            val params = printParameters(expr.parameters)
            val returnType = expr.richReturnType?.let { " -> ${it.render()}" } ?: ""
            val singleReturn = expr.body.singleOrNull() as? Stmt.Return
            return if (singleReturn?.value != null) {
                "fn($params)$returnType => ${expr(singleReturn.value, 0, level)}"
            } else {
                "fn($params)$returnType ${printBlock(expr.body, level)}"
            }
        }
    }
}
