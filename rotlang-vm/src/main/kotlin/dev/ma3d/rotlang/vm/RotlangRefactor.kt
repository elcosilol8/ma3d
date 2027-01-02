package dev.ma3d.rotlang.vm

/**
 * Source refactorings for the Rotlang language server: organize imports,
 * extract/inline variable, flip if/else, compound-assignment conversion and
 * rename validation.
 *
 * Every refactoring is a pure function from source text to a list of
 * [LspTextEdit]s (or a typed refusal explaining why it cannot apply), so
 * Studio, the LSP transport and tests share one implementation and no edit
 * is ever applied half-way. Edits are computed from AST spans, never from
 * regexes over code, and [applyEdits] verifies the result still parses
 * before returning it: a refactoring that would break the file refuses
 * instead of corrupting it.
 */
public object RotlangRefactor {
    /** Outcome of one refactoring request. */
    public sealed interface Result {
        /** Edits to apply, in source order. */
        public data class Edits(
            public val title: String,
            public val edits: List<LspTextEdit>,
        ) : Result

        /** The refactoring does not apply here; [reason] is user-facing. */
        public data class Refused(
            public val reason: String,
        ) : Result
    }

    private val KEYWORDS =
        setOf(
            "val",
            "var",
            "let",
            "fun",
            "fn",
            "if",
            "else",
            "when",
            "while",
            "do",
            "for",
            "in",
            "is",
            "return",
            "break",
            "continue",
            "true",
            "false",
            "null",
            "try",
            "catch",
            "throw",
            "import",
            "from",
            "as",
            "export",
            "match",
            "yield",
            "data",
            "class",
            "sealed",
            "interface",
            "enum",
            "object",
            "companion",
            "scene",
            "archetype",
            "suspend",
            "infix",
            "operator",
            "extension",
            "this",
            "it",
            "by",
            "lazy",
            "observable",
        )

    /** True when [name] can be declared in Rotlang source. */
    public fun isValidIdentifier(name: String): Boolean = name.matches(Regex("[A-Za-z_][A-Za-z0-9_]*")) && name !in KEYWORDS

    /**
     * Problems with renaming [oldName] to [newName] in [source]: invalid
     * identifier, keyword, builtin/host shadowing, or a clash with an
     * existing top-level declaration. Empty means the rename is safe to
     * offer (the LSP rename itself computes the occurrence edits).
     */
    public fun validateRename(
        source: String,
        oldName: String,
        newName: String,
        hostFunctionNames: Set<String> = emptySet(),
    ): List<String> {
        val problems = mutableListOf<String>()
        if (newName == oldName) problems += "new name is the same as the old name"
        if (!newName.matches(Regex("[A-Za-z_][A-Za-z0-9_]*"))) {
            problems += "'$newName' is not a valid Rotlang identifier"
        }
        if (newName in KEYWORDS) problems += "'$newName' is a Rotlang keyword"
        if (Builtins.signature(newName) != null) problems += "'$newName' shadows a builtin function"
        if (newName in hostFunctionNames) problems += "'$newName' shadows a host function"
        if (newName.startsWith("__rot_")) problems += "names starting with __rot_ are reserved for generated code"
        val program = parseOrNull(source)
        if (program != null && newName != oldName) {
            val declared =
                program.functions.map { it.name } +
                    program.types.map { it.name } +
                    program.body.filterIsInstance<Stmt.Declare>().map { it.name }
            if (newName in declared) problems += "'$newName' is already declared at top level"
        }
        return problems
    }

    /**
     * Sorts imports by module, sorts and dedupes imported names, and drops
     * names (and whole imports) that nothing references. Bare imports
     * without names or alias are kept: they may exist for side effects.
     */
    public fun organizeImports(source: String): Result {
        val program = parseOrNull(source) ?: return Result.Refused("source does not parse")
        if (program.imports.isEmpty()) return Result.Refused("no imports to organize")
        val referenced = referencedNames(program)
        val kept = mutableListOf<String>()
        for (import in program.imports.sortedBy { it.module }) {
            val names = import.names
            when {
                names != null -> {
                    val used = names.filter { it in referenced }.distinct().sorted()
                    if (used.isNotEmpty()) {
                        kept += "import { ${used.joinToString(", ")} } from \"${import.module}\""
                    }
                }
                import.alias != null -> {
                    if (import.alias in referenced) kept += "import \"${import.module}\" as ${import.alias}"
                }
                else -> kept += "import \"${import.module}\""
            }
        }
        val first = program.imports.minOf { it.span.offset }
        // Import spans cover the head token only; extend to the end of
        // the last import statement, following multi-line brace lists.
        val lastImport = program.imports.maxByOrNull { it.span.offset }!!
        val lastEnd = statementLineEnd(source, lastImport.span.offset)
        val replacement = kept.joinToString("\n")
        if (source.substring(first, lastEnd) == replacement) {
            return Result.Refused("imports are already organized")
        }
        return Result.Edits(
            "Organize imports",
            listOf(edit(source, first, lastEnd, replacement)),
        )
    }

    /**
     * Extracts the expression selected by [startOffset]..[endOffset] into a
     * new `val [name]` declared on the line above the selection, replacing
     * the selection with the name. Refuses selections that are not a single
     * expression, span a declaration, or reuse an existing name.
     */
    public fun extractVariable(
        source: String,
        startOffset: Int,
        endOffset: Int,
        name: String,
    ): Result {
        if (!isValidIdentifier(name)) return Result.Refused("'$name' is not a valid variable name")
        if (startOffset < 0 || endOffset > source.length || startOffset >= endOffset) {
            return Result.Refused("empty or out-of-range selection")
        }
        val selection = source.substring(startOffset, endOffset).trim()
        if (selection.isEmpty()) return Result.Refused("empty selection")
        if (parseOrNull("val __probe = ($selection)") == null) {
            return Result.Refused("selection is not a single expression")
        }
        val program = parseOrNull(source) ?: return Result.Refused("source does not parse")
        if (name in referencedNames(program) || name in declaredNames(program)) {
            return Result.Refused("'$name' is already used in this file")
        }
        val lineStart = source.lastIndexOf('\n', startOffset - 1) + 1
        val indent = source.substring(lineStart, startOffset).takeWhile { it == ' ' || it == '\t' }
        val declaration = "${indent}val $name = $selection\n"
        return Result.Edits(
            "Extract variable '$name'",
            listOf(
                edit(source, lineStart, lineStart, declaration),
                edit(source, startOffset, endOffset, name),
            ),
        )
    }

    /**
     * Inlines a `val` (or never-reassigned `var`) named [name]: replaces
     * every use with its initializer and deletes the declaration. Refuses
     * when the initializer has side effects and is used more than once,
     * when the variable is reassigned, or when it is exported/top-level
     * state other code may observe.
     */
    public fun inlineVariable(
        source: String,
        name: String,
    ): Result {
        val program = parseOrNull(source) ?: return Result.Refused("source does not parse")
        val declarations = mutableListOf<Stmt.Declare>()
        collectDeclarations(program.body, declarations, topLevel = true)
        for (function in program.functions) collectDeclarations(function.body, declarations, topLevel = false)
        val declaration =
            declarations.firstOrNull { it.name == name }
                ?: return Result.Refused("no declaration of '$name' found")
        if (declaration.exported) return Result.Refused("'$name' is exported; inlining would change the module API")
        if (program.body.any { it is Stmt.Declare && it.name == name }) {
            return Result.Refused("'$name' is a top-level global; inlining would change hot-reload state")
        }
        if (isAssigned(program, name)) return Result.Refused("'$name' is reassigned and cannot be inlined")
        val uses = variableUses(program, name).filter { it.offset > declaration.span.offset }
        if (uses.isEmpty()) return Result.Refused("'$name' is never used; delete it instead of inlining")
        if (uses.size > 1 && hasSideEffects(declaration.initializer)) {
            return Result.Refused("initializer of '$name' has side effects and is used ${uses.size} times")
        }
        // Expression spans cover the head token, not the extent; the
        // initializer text is the rest of the declaration line after '='.
        val declarationLineEnd =
            source.indexOf('\n', declaration.span.offset).let { if (it < 0) source.length else it }
        val equals = source.indexOf('=', declaration.span.offset)
        if (equals < 0 || equals > declarationLineEnd) {
            return Result.Refused("cannot locate the initializer of '$name'")
        }
        val initializerText = source.substring(equals + 1, declarationLineEnd).trim()
        if (!bracketsBalanced(initializerText)) {
            return Result.Refused("initializer of '$name' spans multiple lines")
        }
        val replacement = if (needsParentheses(declaration.initializer)) "($initializerText)" else initializerText
        val edits = mutableListOf<LspTextEdit>()
        // Delete the whole declaration line when it stands alone on it.
        val lineStart = source.lastIndexOf('\n', declaration.span.offset - 1) + 1
        val lineEnd = source.indexOf('\n', declaration.span.offset).let { if (it < 0) source.length else it }
        val lineText = source.substring(lineStart, lineEnd).trim()
        if (lineText.startsWith("val $name") || lineText.startsWith("var $name") || lineText.startsWith("let $name")) {
            val deleteEnd = if (lineEnd < source.length) lineEnd + 1 else lineEnd
            edits += edit(source, lineStart, deleteEnd, "")
        } else {
            return Result.Refused("declaration of '$name' shares its line with other code")
        }
        for (use in uses) {
            edits += edit(source, use.offset, use.offset + use.length, replacement)
        }
        return Result.Edits("Inline variable '$name'", edits)
    }

    /**
     * Flips the `if`/`else` whose span contains [offset]: negates the
     * condition and swaps the branches. Refuses without an else branch or
     * when the else branch is an `else if` chain link.
     */
    public fun flipIfElse(
        source: String,
        offset: Int,
    ): Result {
        val program = parseOrNull(source) ?: return Result.Refused("source does not parse")
        val candidates = mutableListOf<Stmt.If>()
        collectIfs(program.body, candidates)
        for (function in program.functions) collectIfs(function.body, candidates)
        // Statement spans cover the head token; containment uses the
        // textual extent of the whole if/else.
        val target =
            candidates
                .filter { offset >= it.span.offset && offset <= statementEnd(source, it) }
                .minByOrNull { statementEnd(source, it) - it.span.offset }
                ?: return Result.Refused("no if statement at the cursor")
        if (target.elseBody.isEmpty()) return Result.Refused("if has no else branch to flip with")
        if (target.elseBody.size == 1 && target.elseBody[0] is Stmt.If) {
            return Result.Refused("else-if chains cannot be flipped as a unit")
        }
        val conditionText =
            parenthesisedText(source, target.span.offset)
                ?: return Result.Refused("cannot locate the if condition")
        val negated =
            when {
                conditionText.startsWith("!") && !conditionText.startsWith("!=") ->
                    conditionText.removePrefix("!").trim().removeSurrounding("(", ")")
                conditionText.contains(" == ") -> conditionText.replaceFirst(" == ", " != ")
                conditionText.contains(" != ") -> conditionText.replaceFirst(" != ", " == ")
                else -> "!($conditionText)"
            }
        val thenText = bodyText(source, target.thenBody)
        val elseText = bodyText(source, target.elseBody)
        val indent = indentOf(source, target.span.offset)
        val replacement =
            "if ($negated) {\n$elseText\n$indent} else {\n$thenText\n$indent}"
        val end = statementEnd(source, target)
        return Result.Edits(
            "Flip if/else",
            listOf(edit(source, target.span.offset, end, replacement)),
        )
    }

    /**
     * Converts every `x = x + e` (and `-`, `*`, `/`, `%`) assignment into
     * the compound form `x += e`. One edit per assignment; refuses when
     * there is nothing to convert.
     */
    public fun compoundAssignments(source: String): Result {
        val program = parseOrNull(source) ?: return Result.Refused("source does not parse")
        val assignments = mutableListOf<Stmt.Assign>()
        collectAssignments(program.body, assignments)
        for (function in program.functions) collectAssignments(function.body, assignments)
        val edits = mutableListOf<LspTextEdit>()
        for (assignment in assignments) {
            val value = assignment.value as? Expr.Binary ?: continue
            val operator =
                when (value.op) {
                    BinaryOp.ADD -> "+="
                    BinaryOp.SUB -> "-="
                    BinaryOp.MUL -> "*="
                    BinaryOp.DIV -> "/="
                    BinaryOp.MOD -> "%="
                    else -> continue
                }
            val left = value.left as? Expr.Variable ?: continue
            if (left.name != assignment.name) continue
            // The right-hand side runs to the end of the assignment
            // line; a semicolon means shared-line code we do not touch.
            val rhsStart = exprStart(value.right)
            val lineEnd =
                source.indexOf('\n', rhsStart).let { if (it < 0) source.length else it }
            val rhsText = source.substring(rhsStart, lineEnd).trim()
            if (';' in rhsText || !bracketsBalanced(rhsText)) continue
            val rhs = if (value.right is Expr.Binary) "($rhsText)" else rhsText
            val end = rhsStart + rhsText.length
            edits += edit(source, assignment.span.offset, end, "${assignment.name} $operator $rhs")
        }
        if (edits.isEmpty()) return Result.Refused("no self-assignments to convert")
        return Result.Edits("Use compound assignments", edits)
    }

    /**
     * Applies [edits] to [source] and returns the new text, or null when
     * edits overlap or the result no longer parses. This is the safety net
     * every refactoring above is expected to pass through.
     */
    public fun applyEdits(
        source: String,
        edits: List<LspTextEdit>,
    ): String? {
        val spans =
            edits.map { edit ->
                val start = offsetOf(source, edit.range.start) ?: return null
                val end = offsetOf(source, edit.range.end) ?: return null
                if (end < start) return null
                Triple(start, end, edit.newText)
            }
        val sorted = spans.sortedByDescending { it.first }
        var previousStart = Int.MAX_VALUE
        var result = source
        for ((start, end, text) in sorted) {
            if (end > previousStart) return null // overlapping edits
            previousStart = start
            result = result.substring(0, start) + text + result.substring(end)
        }
        return if (parseOrNull(result) != null) result else null
    }

    // -- helpers ------------------------------------------------------------

    /** Smallest offset among an expression and its descendants. */
    private fun exprStart(expr: Expr): Int {
        var start = expr.span.offset
        AstWalk.forEachExpr(Program(emptyList(), listOf(Stmt.Expression(expr, expr.span)))) { node ->
            if (node.span.offset < start) start = node.span.offset
        }
        return start
    }

    /** True when brackets balance within [text] (single-line extent). */
    private fun bracketsBalanced(text: String): Boolean {
        var depth = 0
        var inString = false
        var index = 0
        while (index < text.length) {
            val char = text[index]
            when {
                inString && char == '\\' -> index += 1
                char == '"' -> inString = !inString
                !inString && (char == '(' || char == '[' || char == '{') -> depth += 1
                !inString && (char == ')' || char == ']' || char == '}') -> depth -= 1
            }
            if (depth < 0) return false
            index += 1
        }
        return depth == 0 && !inString
    }

    /**
     * End of the statement starting at [offset]: end of its line,
     * extended across lines while braces are unbalanced or the line
     * ends with a comma (multi-line import lists).
     */
    private fun statementLineEnd(
        source: String,
        offset: Int,
    ): Int {
        var end = source.indexOf('\n', offset).let { if (it < 0) source.length else it }
        while (end < source.length) {
            val text = source.substring(offset, end)
            if (bracketsBalanced(text) && !text.trimEnd().endsWith(",")) break
            val next = source.indexOf('\n', end + 1).let { if (it < 0) source.length else it }
            if (next == end) break
            end = next
        }
        return end
    }

    /** Text inside the first balanced `(...)` at or after [from]. */
    private fun parenthesisedText(
        source: String,
        from: Int,
    ): String? {
        var cursor = from
        while (cursor < source.length && source[cursor] != '(') cursor += 1
        if (cursor >= source.length) return null
        val start = cursor + 1
        var depth = 0
        var inString = false
        while (cursor < source.length) {
            val char = source[cursor]
            when {
                inString && char == '\\' -> cursor += 1
                char == '"' -> inString = !inString
                !inString && char == '(' -> depth += 1
                !inString && char == ')' -> {
                    depth -= 1
                    if (depth == 0) return source.substring(start, cursor).trim()
                }
            }
            cursor += 1
        }
        return null
    }

    private fun parseOrNull(source: String): Program? = (Rotlang.parse(source) as? ParseResult.Ok)?.program

    private fun edit(
        source: String,
        startOffset: Int,
        endOffset: Int,
        newText: String,
    ): LspTextEdit = LspTextEdit(LspRange(positionOf(source, startOffset), positionOf(source, endOffset)), newText)

    private fun positionOf(
        source: String,
        offset: Int,
    ): LspPosition {
        val clamped = offset.coerceIn(0, source.length)
        var line = 0
        var lineStart = 0
        for (index in 0 until clamped) {
            if (source[index] == '\n') {
                line += 1
                lineStart = index + 1
            }
        }
        return LspPosition(line, clamped - lineStart)
    }

    private fun offsetOf(
        source: String,
        position: LspPosition,
    ): Int? {
        if (position.line < 0 || position.character < 0) return null
        var line = 0
        var index = 0
        while (line < position.line) {
            val newline = source.indexOf('\n', index)
            if (newline < 0) return null
            index = newline + 1
            line += 1
        }
        val lineEnd = source.indexOf('\n', index).let { if (it < 0) source.length else it }
        val offset = index + position.character
        return if (offset <= lineEnd) offset else null
    }

    private fun indentOf(
        source: String,
        offset: Int,
    ): String {
        val lineStart = source.lastIndexOf('\n', offset - 1) + 1
        return source.substring(lineStart, offset).takeWhile { it == ' ' || it == '\t' }
    }

    /**
     * Text inside a branch block. Statement spans cover head tokens, so
     * the extent comes from balancing the block braces in the source.
     */
    private fun bodyText(
        source: String,
        body: List<Stmt>,
    ): String {
        if (body.isEmpty()) return ""
        var brace = body.first().span.offset - 1
        while (brace >= 0 && source[brace] != '{') brace -= 1
        if (brace < 0) return ""
        val end = skipBlock(source, brace) ?: return ""
        return source.substring(brace + 1, end - 1).trim('\n')
    }

    /**
     * End offset of an if/else statement including its closing brace,
     * found by balancing braces from the then-block so nested blocks,
     * lambdas and map literals inside either branch cannot truncate it.
     * String literals are skipped so braces in text do not count.
     */
    private fun statementEnd(
        source: String,
        statement: Stmt.If,
    ): Int {
        var cursor = statement.condition.span.offset + statement.condition.span.length
        // Then block.
        cursor = skipBlock(source, cursor) ?: return source.length
        // Optional else keyword, then the else block.
        while (cursor < source.length && source[cursor].isWhitespace()) cursor += 1
        if (source.startsWith("else", cursor)) {
            cursor += 4
            return skipBlock(source, cursor) ?: source.length
        }
        return cursor
    }

    /** Offset just past the balanced `{ ... }` at or after [from]. */
    private fun skipBlock(
        source: String,
        from: Int,
    ): Int? {
        var cursor = from
        while (cursor < source.length && source[cursor] != '{') cursor += 1
        if (cursor >= source.length) return null
        var depth = 0
        while (cursor < source.length) {
            when (source[cursor]) {
                '"' -> {
                    cursor += 1
                    while (cursor < source.length && source[cursor] != '"') {
                        if (source[cursor] == '\\') cursor += 1
                        cursor += 1
                    }
                }
                '{' -> depth += 1
                '}' -> {
                    depth -= 1
                    if (depth == 0) return cursor + 1
                }
            }
            cursor += 1
        }
        return null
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

    private fun declaredNames(program: Program): Set<String> = (program.functions.map { it.name } + program.types.map { it.name }).toSet()

    private fun collectDeclarations(
        statements: List<Stmt>,
        out: MutableList<Stmt.Declare>,
        topLevel: Boolean,
    ) {
        for (statement in statements) {
            when (statement) {
                is Stmt.Declare -> out += statement
                is Stmt.If -> {
                    collectDeclarations(statement.thenBody, out, topLevel)
                    collectDeclarations(statement.elseBody, out, topLevel)
                }
                is Stmt.While -> collectDeclarations(statement.body, out, topLevel)
                is Stmt.DoWhile -> collectDeclarations(statement.body, out, topLevel)
                is Stmt.For -> collectDeclarations(statement.body, out, topLevel)
                is Stmt.Block -> collectDeclarations(statement.body, out, topLevel)
                is Stmt.TryCatch -> {
                    collectDeclarations(statement.body, out, topLevel)
                    collectDeclarations(statement.catchBody, out, topLevel)
                }
                is Stmt.Match -> statement.branches.forEach { collectDeclarations(it.body, out, topLevel) }
                else -> Unit
            }
        }
    }

    private fun collectIfs(
        statements: List<Stmt>,
        out: MutableList<Stmt.If>,
    ) {
        for (statement in statements) {
            when (statement) {
                is Stmt.If -> {
                    out += statement
                    collectIfs(statement.thenBody, out)
                    collectIfs(statement.elseBody, out)
                }
                is Stmt.While -> collectIfs(statement.body, out)
                is Stmt.DoWhile -> collectIfs(statement.body, out)
                is Stmt.For -> collectIfs(statement.body, out)
                is Stmt.Block -> collectIfs(statement.body, out)
                is Stmt.TryCatch -> {
                    collectIfs(statement.body, out)
                    collectIfs(statement.catchBody, out)
                }
                is Stmt.Match -> statement.branches.forEach { collectIfs(it.body, out) }
                else -> Unit
            }
        }
    }

    private fun collectAssignments(
        statements: List<Stmt>,
        out: MutableList<Stmt.Assign>,
    ) {
        for (statement in statements) {
            when (statement) {
                is Stmt.Assign -> out += statement
                is Stmt.If -> {
                    collectAssignments(statement.thenBody, out)
                    collectAssignments(statement.elseBody, out)
                }
                is Stmt.While -> collectAssignments(statement.body, out)
                is Stmt.DoWhile -> collectAssignments(statement.body, out)
                is Stmt.For -> collectAssignments(statement.body, out)
                is Stmt.Block -> collectAssignments(statement.body, out)
                is Stmt.TryCatch -> {
                    collectAssignments(statement.body, out)
                    collectAssignments(statement.catchBody, out)
                }
                is Stmt.Match -> statement.branches.forEach { collectAssignments(it.body, out) }
                else -> Unit
            }
        }
    }

    private fun isAssigned(
        program: Program,
        name: String,
    ): Boolean {
        var assigned = false
        AstWalk.forEachStmt(program) { statement ->
            when (statement) {
                is Stmt.Assign -> if (statement.name == name) assigned = true
                is Stmt.AssignIndex -> if (statement.name == name) assigned = true
                is Stmt.AssignField -> if (statement.name == name) assigned = true
                else -> Unit
            }
        }
        return assigned
    }

    private fun variableUses(
        program: Program,
        name: String,
    ): List<SourceSpan> {
        val uses = mutableListOf<SourceSpan>()
        AstWalk.forEachExpr(program) { expr ->
            if (expr is Expr.Variable && expr.name == name) uses += expr.span
        }
        return uses.sortedBy { it.offset }
    }

    private fun hasSideEffects(expr: Expr): Boolean {
        var effects = false
        AstWalk.forEachExpr(Program(emptyList(), listOf(Stmt.Expression(expr, expr.span)))) { node ->
            if (node is Expr.Call || node is Expr.CallValue) effects = true
        }
        return effects
    }

    private fun needsParentheses(expr: Expr): Boolean =
        expr is Expr.Binary || expr is Expr.Ternary || expr is Expr.Elvis || expr is Expr.Unary
}
