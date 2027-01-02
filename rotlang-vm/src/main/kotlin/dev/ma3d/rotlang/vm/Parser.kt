package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.RotValue

/** Parser output: a [Program] or the first parse error encountered. */
public sealed interface ParseResult {
    public data class Ok(
        public val program: Program,
    ) : ParseResult

    public data class Failed(
        public val error: ScriptError,
    ) : ParseResult
}

/**
 * Recursive-descent parser for Rotlang.
 *
 * Rotlang's primary syntax is Kotlin-inspired but its own language: `fun` /
 * `val` / `var`, brace lambdas with implicit `it` and receiver alias `this`,
 * trailing lambdas for DSLs, `when`, extension/infix/operator functions,
 * `data class` / `sealed class` / `enum class` / `object` / `companion`,
 * delegates (`by lazy`, `by observable`), string templates and nullables
 * (`?.`, `?:`). Gameplay declarations `scene name { enter/tick/draw }` and
 * `archetype name { ... }` are Rotlang's own twist for games. The legacy
 * Rust-flavoured spellings (`fn`, `let`, `match`, `fn(x) => x`, `-> Type`)
 * remain accepted as deprecated aliases so older scripts keep running.
 *
 * Type declarations and DSL sugar desugar to tagged maps plus generated
 * functions (names prefixed `__rot_`, reserved); [Program.types] keeps the
 * declaration metadata for the checker (sealed/enum exhaustiveness) and
 * tooling. Semicolons are optional; newlines are insignificant except after
 * `return`/`throw`/`yield` and for trailing-lambda/infix disambiguation,
 * which require the brace/operator on the same line as the callee/operand.
 */
public class Parser(
    private val tokens: List<Token>,
) {
    private var pos: Int = 0
    private var pendingGreater: Int = 0
    private var syntheticCounter: Int = 0
    private var noTrailingLambda: Int = 0

    // Declaration registries, pre-scanned from tokens so order does not
    // matter (extensions/infix/operators are callable before their text).
    private val extensionNames: MutableSet<String> = mutableSetOf()
    private val infixNames: MutableSet<String> = mutableSetOf()
    private val operatorReceivers: MutableMap<String, MutableList<String>> = mutableMapOf()
    private val declaredTypeNames: MutableSet<String> = mutableSetOf()

    // Filled while parsing type/scene/archetype/delegate declarations.
    private val typeDecls: MutableList<TypeDecl> = mutableListOf()
    private val dataTypes: LinkedHashMap<String, TypeDecl> = LinkedHashMap()
    private val enumEntryValues: MutableMap<String, List<Map<String, RotValue>>> = mutableMapOf()
    private val objectNames: MutableSet<String> = mutableSetOf()
    private val companionFunctions: MutableMap<String, MutableSet<String>> = mutableMapOf()
    private val methodNames: MutableSet<String> = mutableSetOf()
    private val delegates: LinkedHashMap<String, String> = LinkedHashMap()
    private val sceneSections: LinkedHashMap<String, List<String>> = LinkedHashMap()
    private val archetypeNames: MutableList<String> = mutableListOf()
    private var maxComponent: Int = 0
    private val generatedGlobals: MutableList<Stmt> = mutableListOf()

    private class ParseFailure(
        val error: ScriptError,
    ) : RuntimeException(error.message)

    public fun parseProgram(): ParseResult =
        try {
            prescanDeclarations()
            val functions = mutableListOf<FunctionDecl>()
            val body = mutableListOf<Stmt>()
            val imports = mutableListOf<ImportDecl>()
            while (!check(TokenKind.EOF)) {
                skipSemicolons()
                if (check(TokenKind.EOF)) break
                when {
                    check(TokenKind.IMPORT) -> imports += parseImport()
                    check(TokenKind.EXPORT) -> {
                        advance()
                        parseTopLevel(functions, body, exported = true)
                    }
                    else -> parseTopLevel(functions, body, exported = false)
                }
            }
            val generated = generatedDeclarations(functions)
            val allFunctions = functions + generated.first
            val allBody = generated.second + body
            val program =
                Program(allFunctions, allBody, imports, finalizedTypeDecls())
            ParseResult.Ok(rewriteProgram(program))
        } catch (failure: ParseFailure) {
            ParseResult.Failed(failure.error)
        }

    /** One top-level item: function, type/scene/archetype declaration, or statement. */
    @Suppress("CyclomaticComplexMethod") // exhaustive syntax dispatch
    private fun parseTopLevel(
        functions: MutableList<FunctionDecl>,
        body: MutableList<Stmt>,
        exported: Boolean,
    ) {
        when {
            check(TokenKind.FN) -> functions += parseFunction(exported = exported)
            isIdent("suspend") && peekAt(1).kind == TokenKind.FN -> {
                advance()
                functions += parseFunction(exported = exported, suspend = true)
            }
            isIdent("infix") && peekAt(1).kind == TokenKind.FN -> {
                advance()
                functions += parseFunction(exported = exported, infix = true)
            }
            isIdent("operator") && peekAt(1).kind == TokenKind.FN -> {
                advance()
                functions += parseFunction(exported = exported, operator = true)
            }
            isIdent("data") && isIdentAt(1, "class") ->
                parseDataClass(functions, exported = exported, sealedParent = null)
            isIdent("class") && peekAt(1).kind == TokenKind.IDENT ->
                parseDataClass(functions, exported = exported, sealedParent = null)
            isIdent("sealed") && (isIdentAt(1, "class") || isIdentAt(1, "interface")) ->
                parseSealed(functions, exported = exported)
            isIdent("enum") && isIdentAt(1, "class") -> parseEnum(functions, body, exported = exported)
            isIdent("object") && peekAt(1).kind == TokenKind.IDENT ->
                parseObject(functions, body, exported = exported, sealedParent = null)
            isIdent("scene") && peekAt(1).kind == TokenKind.IDENT && peekAt(2).kind == TokenKind.LBRACE ->
                parseScene(functions)
            isIdent("archetype") && peekAt(1).kind == TokenKind.IDENT && peekAt(2).kind == TokenKind.LBRACE ->
                parseArchetype()
            check(TokenKind.LET) || check(TokenKind.VAR) -> {
                val declared = parseDeclare(exported = exported, topLevel = true)
                if (declared is Stmt.Block && declared.transparent) {
                    body += declared.body
                } else {
                    body += declared
                }
            }
            else -> {
                val statement = parseStatement()
                if (statement is Stmt.Block && statement.transparent) {
                    body += statement.body
                } else {
                    body += statement
                }
            }
        }
    }

    private fun isIdent(text: String): Boolean = current().kind == TokenKind.IDENT && current().lexeme == text

    private fun isIdentAt(
        distance: Int,
        text: String,
    ): Boolean = peekAt(distance).kind == TokenKind.IDENT && peekAt(distance).lexeme == text

    /**
     * Token pre-scan for hoisted declaration names: extensions, infix and
     * operator functions, and type names. Contextual keywords (`data`,
     * `sealed`, `enum`, `object`, `scene`, `archetype`, `infix`, `operator`,
     * `suspend`, `by`, `companion`) stay plain identifiers everywhere else,
     * so existing
     * scripts using them as variable names keep working.
     */
    @Suppress("CyclomaticComplexMethod") // exhaustive syntax dispatch
    private fun prescanDeclarations() {
        var i = 0

        fun kindAt(index: Int): TokenKind = tokens.getOrElse(index) { tokens.last() }.kind

        fun lexemeAt(index: Int): String = tokens.getOrElse(index) { tokens.last() }.lexeme
        while (i < tokens.size) {
            val lexeme = lexemeAt(i)
            when {
                kindAt(i) == TokenKind.FN &&
                    kindAt(i + 1) == TokenKind.IDENT &&
                    kindAt(i + 2) == TokenKind.DOT &&
                    kindAt(i + 3) == TokenKind.IDENT -> {
                    extensionNames += lexemeAt(i + 3)
                    i += 4
                }
                kindAt(i) == TokenKind.IDENT && lexeme == "infix" && kindAt(i + 1) == TokenKind.FN -> {
                    val nameIndex = if (kindAt(i + 3) == TokenKind.DOT) i + 4 else i + 2
                    if (kindAt(nameIndex) == TokenKind.IDENT) infixNames += lexemeAt(nameIndex)
                    i += 2
                }
                kindAt(i) == TokenKind.IDENT && lexeme == "operator" && kindAt(i + 1) == TokenKind.FN -> {
                    if (kindAt(i + 3) == TokenKind.DOT && kindAt(i + 4) == TokenKind.IDENT) {
                        operatorReceivers.getOrPut(lexemeAt(i + 4)) { mutableListOf() } += lexemeAt(i + 2)
                    } else if (kindAt(i + 2) == TokenKind.IDENT) {
                        operatorReceivers.getOrPut(lexemeAt(i + 2)) { mutableListOf() } += ""
                    }
                    i += 2
                }
                kindAt(i) == TokenKind.IDENT &&
                    lexeme in setOf("data", "sealed", "enum") &&
                    lexemeAt(i + 1) in setOf("class", "interface") &&
                    kindAt(i + 2) == TokenKind.IDENT -> {
                    declaredTypeNames += lexemeAt(i + 2)
                    i += 3
                }
                kindAt(i) == TokenKind.IDENT && lexeme == "object" && kindAt(i + 1) == TokenKind.IDENT -> {
                    declaredTypeNames += lexemeAt(i + 1)
                    i += 2
                }
                else -> i++
            }
        }
    }

    // -- token helpers -------------------------------------------------------

    private fun current(): Token = tokens[pos]

    private fun check(kind: TokenKind): Boolean = current().kind == kind

    private fun advance(): Token {
        val token = current()
        if (pos < tokens.size - 1) pos++
        return token
    }

    private fun match(kind: TokenKind): Boolean =
        if (check(kind)) {
            advance()
            true
        } else {
            false
        }

    private fun peekAt(distance: Int): Token = tokens[minOf(pos + distance, tokens.size - 1)]

    private fun describe(token: Token): String = if (token.kind == TokenKind.EOF) "end of input" else "'${token.lexeme}'"

    private fun fail(
        message: String,
        token: Token = current(),
    ): Nothing = throw ParseFailure(ScriptError(ErrorKind.PARSE, message, token.span))

    private fun expect(
        kind: TokenKind,
        what: String,
    ): Token = if (check(kind)) advance() else fail("Expected $what but found ${describe(current())}")

    private fun skipSemicolons() {
        while (match(TokenKind.SEMICOLON)) {
            // consume separators
        }
    }

    private fun syntheticName(prefix: String): String = "\$$prefix${syntheticCounter++}"

    // -- imports -------------------------------------------------------------

    private fun parseImport(): ImportDecl {
        val token = advance() // import
        return when {
            check(TokenKind.LBRACE) -> {
                advance()
                val names = mutableListOf<String>()
                while (!check(TokenKind.RBRACE)) {
                    names += expect(TokenKind.IDENT, "an imported name").lexeme
                    if (!match(TokenKind.COMMA)) break
                }
                expect(TokenKind.RBRACE, "'}' after imported names")
                expect(TokenKind.FROM, "'from' after imported names")
                val module = expect(TokenKind.STRING_LITERAL, "a module path string")
                ImportDecl(stringLiteral(module), names, null, token.span)
            }
            check(TokenKind.STRING_LITERAL) -> {
                val module = advance()
                val alias =
                    if (match(TokenKind.AS)) {
                        expect(TokenKind.IDENT, "an alias after 'as'").lexeme
                    } else {
                        null
                    }
                ImportDecl(stringLiteral(module), null, alias, token.span)
            }
            else -> fail("Expected a module path string or '{ names } from \"path\"' after 'import'")
        }
    }

    private fun stringLiteral(token: Token): String =
        (token.literal as? RotValue.StringValue)?.value
            ?: fail("Expected a plain string literal", token)

    // -- types ---------------------------------------------------------------

    /** Parses a rich type; also returns its erasure for the legacy annotation slot. */
    private fun parseType(): TypeExpr {
        val first = parsePostfixType()
        if (!check(TokenKind.PIPE)) return first
        val members = mutableListOf(first)
        while (match(TokenKind.PIPE)) {
            members += parsePostfixType()
        }
        return TypeExpr.unionOf(members)
    }

    private fun parsePostfixType(): TypeExpr {
        var type = parsePrimaryType()
        while (check(TokenKind.QUESTION)) {
            advance()
            type = TypeExpr.nullable(type)
        }
        return type
    }

    @Suppress("CyclomaticComplexMethod") // exhaustive syntax dispatch
    private fun parsePrimaryType(): TypeExpr {
        if (isIdent("suspend") &&
            (peekAt(1).kind == TokenKind.LPAREN || peekAt(1).kind == TokenKind.IDENT)
        ) {
            advance() // suspend
            val inner = parsePrimaryType()
            if (inner is TypeExpr.FunctionType) return inner.copy(suspend = true)
            fail("Only a function type can be 'suspend', as in 'suspend (Int) -> Unit'")
        }
        if (check(TokenKind.LPAREN)) {
            advance()
            val params = mutableListOf<TypeExpr>()
            if (!check(TokenKind.RPAREN)) {
                while (true) {
                    params += parseType()
                    if (!match(TokenKind.COMMA)) break
                }
            }
            expect(TokenKind.RPAREN, "')' in type")
            if (match(TokenKind.ARROW)) {
                return TypeExpr.FunctionType(params, parsePostfixType())
            }
            if (params.size == 1) return params[0]
            fail("Parenthesised type must be a single type or a function type '(A) -> B'")
        }
        val token =
            expect(
                TokenKind.IDENT,
                "a type name (Int, Float, Bool, String, Unit, List, Map, Null, Function, Any, or a type variable)",
            )
        val name =
            when (token.lexeme) {
                "Double" -> "Float"
                "Boolean" -> "Bool"
                else -> token.lexeme
            }
        if (check(TokenKind.LT)) {
            advance()
            val args = mutableListOf<TypeExpr>()
            while (true) {
                // Variance annotations (`List<out T>`, `List<in T>`) are
                // accepted and erased: List/Map are covariant in the checker
                // and function parameters contravariant, Kotlin-style.
                if (isIdent("out") || check(TokenKind.IN)) advance()
                args += parseType()
                when {
                    match(TokenKind.COMMA) -> Unit
                    consumeGreater() -> return TypeExpr.Generic(name, args)
                    else -> fail("Expected ',' or '>' in generic type arguments")
                }
            }
        }
        // Receiver function type: `Int.() -> Unit`, `Scope.(Int) -> Bool`.
        // Erases to a function type whose first parameter is the receiver,
        // which is exactly how receiver lambdas are invoked.
        if (check(TokenKind.DOT) && peekAt(1).kind == TokenKind.LPAREN) {
            advance() // .
            advance() // (
            val params = mutableListOf<TypeExpr>(TypeExpr.Named(name))
            if (!check(TokenKind.RPAREN)) {
                while (true) {
                    params += parseType()
                    if (!match(TokenKind.COMMA)) break
                }
            }
            expect(TokenKind.RPAREN, "')' in receiver function type")
            expect(TokenKind.ARROW, "'->' in receiver function type")
            return TypeExpr.FunctionType(params, parsePostfixType())
        }
        val known = name in KNOWN_TYPES || name in declaredTypeNames
        return if (known) {
            TypeExpr.Named(name)
        } else if (name.length == 1 && name[0].isUpperCase()) {
            TypeExpr.Variable(name)
        } else {
            // Unknown named types are kept; the checker reports them with context.
            TypeExpr.Named(name)
        }
    }

    /** Consumes a `>` closing generic arguments, splitting a lexed `>>` when needed. */
    private fun consumeGreater(): Boolean {
        if (pendingGreater > 0) {
            pendingGreater--
            return true
        }
        return when {
            check(TokenKind.GT) -> {
                advance()
                true
            }
            check(TokenKind.SHR) -> {
                advance()
                pendingGreater++
                true
            }
            else -> false
        }
    }

    // -- declarations --------------------------------------------------------

    private fun parseParameters(): List<Parameter> {
        expect(TokenKind.LPAREN, "'(' before parameters")
        val parameters = mutableListOf<Parameter>()
        if (!check(TokenKind.RPAREN)) {
            while (true) {
                val paramName = expect(TokenKind.IDENT, "a parameter name")
                val rich = if (match(TokenKind.COLON)) parseType() else null
                val default = if (match(TokenKind.ASSIGN)) parseExpression() else null
                parameters +=
                    Parameter(
                        paramName.lexeme,
                        rich?.erased(),
                        paramName.span,
                        richType = rich,
                        defaultValue = default,
                    )
                if (!match(TokenKind.COMMA)) break
                if (check(TokenKind.RPAREN)) break
            }
        }
        expect(TokenKind.RPAREN, "')' after parameters")
        return parameters
    }

    private fun parseFunction(
        exported: Boolean,
        infix: Boolean = false,
        operator: Boolean = false,
        suspend: Boolean = false,
    ): FunctionDecl {
        val fnToken = advance() // fun (legacy fn)
        val leadingTypeParameters =
            if (check(TokenKind.LT)) parseTypeParameters() else emptyList()
        // Extension receiver: `fun Int.doubled()`, `fun List<Int>.total()`.
        var receiverType: TypeExpr? = null
        if (check(TokenKind.IDENT)) {
            val save = pos
            val candidate = tryParseType()
            if (candidate != null && check(TokenKind.DOT) && peekAt(1).kind == TokenKind.IDENT) {
                advance() // .
                receiverType = candidate
            } else {
                pos = save
            }
        }
        val name = expect(TokenKind.IDENT, "a function name after 'fun'")
        val typeParameters =
            leadingTypeParameters + if (check(TokenKind.LT)) parseTypeParameters() else emptyList()
        val declaredParameters = parseParameters()
        val parameters =
            if (receiverType != null) {
                listOf(
                    Parameter(
                        "this",
                        receiverType.erased(),
                        fnToken.span,
                        richType = receiverType,
                    ),
                ) + declaredParameters
            } else {
                declaredParameters
            }
        val richReturn =
            when {
                match(TokenKind.ARROW) -> parseType()
                match(TokenKind.COLON) -> parseType()
                else -> null
            }
        // Single-expression body: `fun double(x: Int): Int = x * 2`.
        val body =
            if (match(TokenKind.ASSIGN)) {
                listOf(Stmt.Return(parseExpression(), fnToken.span))
            } else {
                parseBlock()
            }
        return FunctionDecl(
            name.lexeme,
            parameters,
            richReturn?.erased(),
            body,
            fnToken.span,
            typeParameters = typeParameters,
            richReturnType = richReturn,
            exported = exported,
            receiverType = receiverType?.render(),
            infix = infix,
            operator = operator,
            suspend = suspend,
        )
    }

    /** Speculative type parse; null (and no consumption) when it is not a type. */
    private fun tryParseType(): TypeExpr? {
        val save = pos
        val saveGreater = pendingGreater
        return try {
            parsePrimaryType()
        } catch (failure: ParseFailure) {
            pos = save
            pendingGreater = saveGreater
            null
        }
    }

    private fun parseBlock(): List<Stmt> {
        expect(TokenKind.LBRACE, "'{' to start a block")
        val statements = mutableListOf<Stmt>()
        while (!check(TokenKind.RBRACE)) {
            if (check(TokenKind.EOF)) fail("Expected '}' to close the block but found end of input")
            skipSemicolons()
            if (check(TokenKind.RBRACE)) break
            val localSuspend =
                isIdent("suspend") &&
                    peekAt(1).kind == TokenKind.FN &&
                    peekAt(2).kind == TokenKind.IDENT
            if ((check(TokenKind.FN) && peekAt(1).kind == TokenKind.IDENT) || localSuspend) {
                // Local function: desugars to a val holding a lambda. It can
                // capture enclosing locals by value; direct self-recursion
                // needs a top-level fun (the name is not bound yet inside).
                if (localSuspend) advance() // suspend
                val local = parseFunction(exported = false, suspend = localSuspend)
                statements +=
                    Stmt.Declare(
                        local.name,
                        false,
                        null,
                        Expr.Lambda(
                            local.parameters,
                            local.returnTypeAnnotation,
                            local.body,
                            local.span,
                            local.richReturnType,
                            suspend = local.suspend,
                        ),
                        local.span,
                    )
                continue
            }
            val statement = parseStatement()
            if (statement is Stmt.Block && statement.transparent) {
                statements += statement.body
            } else {
                statements += statement
            }
        }
        advance() // }
        return statements
    }

    private fun parseCondition(): Expr {
        // `(a + b) { }` vs a parenthesised condition: postfix parsing stops
        // before '{' because '{' is not an operator, and trailing lambdas are
        // disabled here so `if (ready()) { ... }` keeps its then-block.
        noTrailingLambda++
        try {
            return parseExpression()
        } finally {
            noTrailingLambda--
        }
    }

    /** Parses an expression with trailing lambdas disabled (block follows). */
    private fun parseExpressionNoTrailing(): Expr {
        noTrailingLambda++
        try {
            return parseExpression()
        } finally {
            noTrailingLambda--
        }
    }

    private fun parseDeclare(
        exported: Boolean = false,
        topLevel: Boolean = false,
    ): Stmt {
        val token = advance() // val/var (legacy let)
        val mutable = token.kind == TokenKind.VAR
        return when {
            check(TokenKind.LPAREN) -> parsePositionalDestructure(token, mutable)
            check(TokenKind.LBRACKET) -> parseListDestructure(token, mutable)
            check(TokenKind.LBRACE) -> parseMapDestructure(token, mutable)
            else -> {
                val name = expect(TokenKind.IDENT, "a variable name after '${token.lexeme}'")
                val rich = if (match(TokenKind.COLON)) parseType() else null
                if (isIdent("by")) {
                    return parseDelegate(name, mutable, topLevel, token)
                }
                expect(
                    TokenKind.ASSIGN,
                    "'=' with an initializer (uninitialized declarations are not supported)",
                )
                val initializer = parseExpression()
                Stmt.Declare(
                    name.lexeme,
                    mutable,
                    rich?.erased(),
                    initializer,
                    token.span,
                    richType = rich,
                    exported = exported,
                )
            }
        }
    }

    /** `val (name, hp) = player`: data-class components, lists index positionally. */
    private fun parsePositionalDestructure(
        token: Token,
        mutable: Boolean,
    ): Stmt {
        advance()
        val names = mutableListOf<String>()
        while (!check(TokenKind.RPAREN)) {
            names += expect(TokenKind.IDENT, "a destructured name").lexeme
            if (!match(TokenKind.COMMA)) break
        }
        expect(TokenKind.RPAREN, "')' after destructured names")
        expect(TokenKind.ASSIGN, "'=' with an initializer")
        val initializer = parseExpression()
        val temp = syntheticName("destructure")
        val statements =
            mutableListOf<Stmt>(
                Stmt.Declare(temp, false, null, initializer, token.span),
            )
        names.forEachIndexed { index, name ->
            maxComponent = maxOf(maxComponent, index + 1)
            statements +=
                Stmt.Declare(
                    name,
                    mutable,
                    null,
                    Expr.Call(
                        "__rot_component${index + 1}",
                        listOf(Expr.Variable(temp, token.span)),
                        token.span,
                    ),
                    token.span,
                )
        }
        return Stmt.Block(statements, token.span, transparent = true)
    }

    /** `val [first, second] = list` destructuring. */
    private fun parseListDestructure(
        token: Token,
        mutable: Boolean,
    ): Stmt {
        advance()
        val names = mutableListOf<String>()
        while (!check(TokenKind.RBRACKET)) {
            names += expect(TokenKind.IDENT, "a destructured name").lexeme
            if (!match(TokenKind.COMMA)) break
        }
        expect(TokenKind.RBRACKET, "']' after destructured names")
        expect(TokenKind.ASSIGN, "'=' with an initializer")
        val initializer = parseExpression()
        val temp = syntheticName("destructure")
        val statements =
            mutableListOf<Stmt>(
                Stmt.Declare(temp, false, RotType.LIST, initializer, token.span),
            )
        names.forEachIndexed { index, name ->
            statements +=
                Stmt.Declare(
                    name,
                    mutable,
                    null,
                    Expr.Index(
                        Expr.Variable(temp, token.span),
                        Expr.Literal(RotValue.IntValue(index.toLong()), token.span),
                        token.span,
                    ),
                    token.span,
                )
        }
        return Stmt.Block(statements, token.span, transparent = true)
    }

    /** `val { hp, name: label } = map` destructuring. */
    private fun parseMapDestructure(
        token: Token,
        mutable: Boolean,
    ): Stmt {
        advance()
        val names = mutableListOf<Pair<String, String>>()
        while (!check(TokenKind.RBRACE)) {
            val field = expect(TokenKind.IDENT, "a destructured field name").lexeme
            val local =
                if (match(TokenKind.COLON)) {
                    expect(TokenKind.IDENT, "a local name after ':'").lexeme
                } else {
                    field
                }
            names += field to local
            if (!match(TokenKind.COMMA)) break
        }
        expect(TokenKind.RBRACE, "'}' after destructured fields")
        expect(TokenKind.ASSIGN, "'=' with an initializer")
        val initializer = parseExpression()
        val temp = syntheticName("destructure")
        val statements =
            mutableListOf<Stmt>(
                Stmt.Declare(temp, false, RotType.MAP, initializer, token.span),
            )
        for ((field, local) in names) {
            statements +=
                Stmt.Declare(
                    local,
                    mutable,
                    null,
                    Expr.Field(Expr.Variable(temp, token.span), field, token.span),
                    token.span,
                )
        }
        return Stmt.Block(statements, token.span, transparent = true)
    }

    // -- statements ----------------------------------------------------------

    private fun parseStatement(): Stmt {
        val token = current()
        return when (token.kind) {
            TokenKind.LET, TokenKind.VAR -> parseDeclare()
            TokenKind.EXPORT -> {
                advance()
                when {
                    check(TokenKind.LET) || check(TokenKind.VAR) -> parseDeclare(exported = true)
                    else -> fail("Only 'let'/'var' can be exported inside a block; 'export fn' is top-level")
                }
            }
            TokenKind.IF -> {
                advance()
                val condition = parseCondition()
                val thenBody = parseBlock()
                val elseBody =
                    when {
                        !match(TokenKind.ELSE) -> emptyList()
                        check(TokenKind.IF) -> listOf(parseStatement())
                        else -> parseBlock()
                    }
                Stmt.If(condition, thenBody, elseBody, token.span)
            }
            TokenKind.WHILE -> {
                advance()
                val condition = parseCondition()
                Stmt.While(condition, parseBlock(), token.span)
            }
            TokenKind.DO -> {
                advance()
                val body = parseBlock()
                expect(TokenKind.WHILE, "'while' after a 'do' block")
                Stmt.DoWhile(body, parseCondition(), token.span)
            }
            TokenKind.FOR -> parseFor()
            TokenKind.TRY -> {
                advance()
                val body = parseBlock()
                expect(TokenKind.CATCH, "'catch' after a 'try' block")
                val catchName =
                    if (match(TokenKind.LPAREN)) {
                        val name = expect(TokenKind.IDENT, "a catch variable name").lexeme
                        expect(TokenKind.RPAREN, "')' after catch variable")
                        name
                    } else if (check(TokenKind.IDENT)) {
                        advance().lexeme
                    } else {
                        null
                    }
                Stmt.TryCatch(body, catchName, parseBlock(), token.span)
            }
            TokenKind.THROW -> {
                advance()
                Stmt.Throw(parseExpression(), token.span)
            }
            TokenKind.YIELD -> {
                advance()
                Stmt.Yield(parseExpression(), token.span)
            }
            TokenKind.MATCH -> parseMatchStatement()
            TokenKind.RETURN -> {
                advance()
                val next = current()
                val hasValue =
                    next.span.line == token.span.line &&
                        next.kind != TokenKind.RBRACE &&
                        next.kind != TokenKind.SEMICOLON &&
                        next.kind != TokenKind.EOF
                Stmt.Return(if (hasValue) parseExpression() else null, token.span)
            }
            TokenKind.BREAK -> {
                advance()
                Stmt.Break(token.span)
            }
            TokenKind.CONTINUE -> {
                advance()
                Stmt.Continue(token.span)
            }
            TokenKind.LBRACE ->
                if (looksLikeBraceLambda()) {
                    val lambda = parseBraceLambda()
                    Stmt.Expression(lambda, lambda.span)
                } else if (looksLikeMapLiteral() && peekAt(1).kind != TokenKind.RBRACE) {
                    // Map literal as a statement (e.g. a lazy delegate body
                    // ending in `{ volume: 7 }`); a plain block otherwise.
                    val map = parseMapLiteral()
                    Stmt.Expression(map, map.span)
                } else {
                    Stmt.Block(parseBlock(), token.span)
                }
            TokenKind.IDENT -> parseIdentStatement()
            TokenKind.PLUS_PLUS, TokenKind.MINUS_MINUS -> {
                advance()
                val name = expect(TokenKind.IDENT, "a variable name after '${token.lexeme}'")
                val op = if (token.kind == TokenKind.PLUS_PLUS) BinaryOp.ADD else BinaryOp.SUB
                Stmt.Assign(
                    name.lexeme,
                    Expr.Binary(
                        op,
                        Expr.Variable(name.lexeme, name.span),
                        Expr.Literal(RotValue.IntValue(1), token.span),
                        token.span,
                    ),
                    token.span,
                )
            }
            else -> {
                val expr = parseExpression()
                Stmt.Expression(expr, expr.span)
            }
        }
    }

    private fun parseFor(): Stmt {
        val token = advance() // for
        val parenthesised = match(TokenKind.LPAREN)
        // Destructuring loop variable: for [k, v] in pairs { ... }
        if (check(TokenKind.LBRACKET)) {
            advance()
            val names = mutableListOf<String>()
            while (!check(TokenKind.RBRACKET)) {
                names += expect(TokenKind.IDENT, "a destructured loop name").lexeme
                if (!match(TokenKind.COMMA)) break
            }
            expect(TokenKind.RBRACKET, "']' after destructured loop names")
            expect(TokenKind.IN, "'in' after the loop variable")
            val iterable = parseExpressionNoTrailing()
            if (parenthesised) expect(TokenKind.RPAREN, "')' after the for iterable")
            val temp = syntheticName("item")
            val declarations =
                names.mapIndexed { index, name ->
                    Stmt.Declare(
                        name,
                        false,
                        null,
                        Expr.Index(
                            Expr.Variable(temp, token.span),
                            Expr.Literal(RotValue.IntValue(index.toLong()), token.span),
                            token.span,
                        ),
                        token.span,
                    )
                }
            return Stmt.For(temp, iterable, declarations + parseBlock(), token.span)
        }
        val name = expect(TokenKind.IDENT, "a loop variable name after 'for'")
        expect(TokenKind.IN, "'in' after the loop variable")
        val iterable = parseExpressionNoTrailing()
        if (parenthesised) expect(TokenKind.RPAREN, "')' after the for iterable")
        return Stmt.For(name.lexeme, iterable, parseBlock(), token.span)
    }

    private fun compoundOp(kind: TokenKind): BinaryOp? =
        when (kind) {
            TokenKind.PLUS_ASSIGN -> BinaryOp.ADD
            TokenKind.MINUS_ASSIGN -> BinaryOp.SUB
            TokenKind.STAR_ASSIGN -> BinaryOp.MUL
            TokenKind.SLASH_ASSIGN -> BinaryOp.DIV
            TokenKind.PERCENT_ASSIGN -> BinaryOp.MOD
            else -> null
        }

    private fun parseIdentStatement(): Stmt {
        val name = current()
        val next = peekAt(1)
        val compound = compoundOp(next.kind)
        return when {
            next.kind == TokenKind.ASSIGN -> {
                advance()
                advance()
                Stmt.Assign(name.lexeme, parseExpression(), name.span)
            }
            compound != null -> {
                advance()
                advance()
                val value =
                    Expr.Binary(
                        compound,
                        Expr.Variable(name.lexeme, name.span),
                        parseExpression(),
                        name.span,
                    )
                Stmt.Assign(name.lexeme, value, name.span)
            }
            next.kind == TokenKind.PLUS_PLUS || next.kind == TokenKind.MINUS_MINUS -> {
                advance()
                val opToken = advance()
                val op = if (opToken.kind == TokenKind.PLUS_PLUS) BinaryOp.ADD else BinaryOp.SUB
                Stmt.Assign(
                    name.lexeme,
                    Expr.Binary(
                        op,
                        Expr.Variable(name.lexeme, name.span),
                        Expr.Literal(RotValue.IntValue(1), name.span),
                        name.span,
                    ),
                    name.span,
                )
            }
            next.kind == TokenKind.LBRACKET -> parseIndexAssign()
            next.kind == TokenKind.DOT &&
                peekAt(2).kind == TokenKind.IDENT &&
                (peekAt(3).kind == TokenKind.ASSIGN || compoundOp(peekAt(3).kind) != null) -> {
                advance() // name
                advance() // .
                val field = advance()
                val opToken = advance()
                val rhs = parseExpression()
                val value =
                    if (opToken.kind == TokenKind.ASSIGN) {
                        rhs
                    } else {
                        Expr.Binary(
                            compoundOp(opToken.kind)!!,
                            Expr.Field(Expr.Variable(name.lexeme, name.span), field.lexeme, field.span),
                            rhs,
                            name.span,
                        )
                    }
                Stmt.AssignField(name.lexeme, field.lexeme, value, name.span)
            }
            else -> {
                val expr = parseExpression()
                Stmt.Expression(expr, expr.span)
            }
        }
    }

    /** Parses `name[index] = value` / compound forms, backtracking if it is just an expression. */
    private fun parseIndexAssign(): Stmt {
        val name = current()
        val save = pos
        advance() // name
        advance() // [
        val index =
            try {
                parseExpression()
            } catch (failure: ParseFailure) {
                pos = save
                val expr = parseExpression()
                return Stmt.Expression(expr, expr.span)
            }
        if (!check(TokenKind.RBRACKET)) {
            pos = save
            val expr = parseExpression()
            return Stmt.Expression(expr, expr.span)
        }
        advance() // ]
        val opToken = current()
        val compound = compoundOp(opToken.kind)
        if (opToken.kind != TokenKind.ASSIGN && compound == null) {
            pos = save
            val expr = parseExpression()
            return Stmt.Expression(expr, expr.span)
        }
        advance()
        val rhs = parseExpression()
        val value =
            if (compound == null) {
                rhs
            } else {
                Expr.Binary(
                    compound,
                    Expr.Index(Expr.Variable(name.lexeme, name.span), index, name.span),
                    rhs,
                    name.span,
                )
            }
        return Stmt.AssignIndex(name.lexeme, index, value, name.span)
    }

    // -- match ---------------------------------------------------------------

    private fun parseMatchStatement(): Stmt {
        val token = advance() // when (legacy match)
        val subjectless = check(TokenKind.LBRACE)
        val subject =
            if (subjectless) {
                Expr.Literal(RotValue.BoolValue(true), token.span)
            } else {
                parseExpressionNoTrailing()
            }
        val branches = parseMatchBranches(statementForm = true, subjectless = subjectless)
        return Stmt.Match(subject, branches, token.span)
    }

    private fun parseMatchExpression(): Expr {
        val token = advance() // when (legacy match)
        val subjectless = check(TokenKind.LBRACE)
        val subject =
            if (subjectless) {
                Expr.Literal(RotValue.BoolValue(true), token.span)
            } else {
                parseExpressionNoTrailing()
            }
        val branches = parseMatchBranches(statementForm = false, subjectless = subjectless)
        return Expr.Match(subject, branches, token.span)
    }

    private fun parseMatchBranches(
        statementForm: Boolean,
        subjectless: Boolean = false,
    ): List<Expr.MatchBranch> {
        expect(TokenKind.LBRACE, "'{' to start when branches")
        val branches = mutableListOf<Expr.MatchBranch>()
        while (!check(TokenKind.RBRACE)) {
            if (check(TokenKind.EOF)) fail("Expected '}' to close when but found end of input")
            skipSemicolons()
            if (check(TokenKind.RBRACE)) break
            val branchToken = current()
            val (pattern, headGuard) =
                if (subjectless) {
                    parseSubjectlessHead(branchToken)
                } else {
                    parseWhenHead(branchToken)
                }
            val guard =
                when {
                    check(TokenKind.IF) -> {
                        advance()
                        val extra = parseExpression()
                        if (headGuard == null) {
                            extra
                        } else {
                            Expr.Binary(BinaryOp.AND, headGuard, extra, branchToken.span)
                        }
                    }
                    else -> headGuard
                }
            expect(TokenKind.ARROW, "'->' after when branch head")
            branches += parseWhenBranchBody(pattern, guard, branchToken, statementForm)
            match(TokenKind.COMMA)
            skipSemicolons()
        }
        advance() // }
        if (branches.isEmpty()) fail("when needs at least one branch")
        return branches
    }

    /** Subjectless `when { cond -> ...; else -> ... }` head. */
    private fun parseSubjectlessHead(branchToken: Token): Pair<Pattern, Expr?> {
        if (check(TokenKind.ELSE)) {
            advance()
            return Pattern.Wildcard(branchToken.span) to null
        }
        // The condition is a guard on a wildcard pattern over subject `true`.
        val condition = parseExpression()
        return Pattern.Wildcard(branchToken.span) to condition
    }

    /**
     * `when (subject)` branch head: patterns separated by commas (Kotlin) or
     * `|` (legacy), `else`, `in range` / `!in expr`, `is Type`, and enum
     * entries (`Kind.BAT`). Returns the pattern plus an optional guard for
     * heads that desugar to a binding + equality/membership test.
     */
    private fun parseWhenHead(branchToken: Token): Pair<Pattern, Expr?> {
        if (check(TokenKind.ELSE)) {
            advance()
            return Pattern.Wildcard(branchToken.span) to null
        }
        if (check(TokenKind.IN) || (check(TokenKind.BANG) && peekAt(1).kind == TokenKind.IN)) {
            val negated = match(TokenKind.BANG)
            advance() // in
            val container = parseExpression()
            val subjectName = syntheticName("whenSubject")
            val membership =
                Expr.Binary(
                    BinaryOp.IN,
                    Expr.Variable(subjectName, branchToken.span),
                    container,
                    branchToken.span,
                )
            val guard =
                if (negated) {
                    Expr.Unary(UnaryOp.NOT, membership, branchToken.span)
                } else {
                    membership
                }
            return Pattern.Binding(subjectName, null, branchToken.span) to guard
        }
        if (check(TokenKind.IDENT) &&
            peekAt(1).kind == TokenKind.DOT &&
            peekAt(2).kind == TokenKind.IDENT
        ) {
            // Enum entry pattern: literal when the enum is already declared,
            // otherwise an equality guard (works regardless of order).
            val enumName = advance().lexeme
            advance() // .
            val entryName = advance().lexeme
            val entryValue =
                enumEntryValues[enumName]
                    ?.firstOrNull { (it["name"] as? RotValue.StringValue)?.value == entryName }
            if (entryValue != null) {
                return Pattern.Literal(RotValue.MapValue(entryValue), branchToken.span) to null
            }
            val subjectName = syntheticName("whenSubject")
            val equality =
                Expr.Binary(
                    BinaryOp.EQ,
                    Expr.Variable(subjectName, branchToken.span),
                    Expr.Field(
                        Expr.Variable(enumName, branchToken.span),
                        entryName,
                        branchToken.span,
                    ),
                    branchToken.span,
                )
            return Pattern.Binding(subjectName, null, branchToken.span) to equality
        }
        val first = parsePattern()
        if (!check(TokenKind.COMMA)) return first to null
        // Comma-separated alternatives, Kotlin-style: `1, 2, 3 -> ...`.
        // Only literal/range/type alternatives may combine.
        val alternatives = mutableListOf(first)
        while (check(TokenKind.COMMA)) {
            // A comma directly before '->' cannot happen here (the head is
            // not finished), so every comma in the head separates patterns.
            advance()
            alternatives += parsePattern()
        }
        for (alternative in alternatives) {
            if (alternative is Pattern.Binding || alternative is Pattern.Wildcard) {
                fail("Bindings and 'else' cannot appear in a comma-separated when branch", branchToken)
            }
        }
        val flattened =
            alternatives.flatMap {
                if (it is Pattern.Or) it.alternatives else listOf(it)
            }
        return Pattern.Or(flattened, branchToken.span) to null
    }

    private fun parseWhenBranchBody(
        pattern: Pattern,
        guard: Expr?,
        branchToken: Token,
        statementForm: Boolean,
    ): Expr.MatchBranch {
        if (check(TokenKind.LBRACE) && !looksLikeBraceLambda()) {
            val body = parseBlock()
            return Expr.MatchBranch(pattern, guard, body, null, branchToken.span)
        }
        val startsStatement =
            check(TokenKind.LET) ||
                check(TokenKind.VAR) ||
                check(TokenKind.RETURN) ||
                check(TokenKind.THROW) ||
                check(TokenKind.BREAK) ||
                check(TokenKind.CONTINUE) ||
                (
                    check(TokenKind.IDENT) &&
                        (peekAt(1).kind == TokenKind.ASSIGN || compoundOp(peekAt(1).kind) != null)
                )
        if (startsStatement) {
            return Expr.MatchBranch(
                pattern,
                guard,
                listOf(parseStatement()),
                null,
                branchToken.span,
            )
        }
        val value = parseExpression()
        return if (statementForm) {
            Expr.MatchBranch(
                pattern,
                guard,
                listOf(Stmt.Expression(value, value.span)),
                null,
                branchToken.span,
            )
        } else {
            Expr.MatchBranch(pattern, guard, emptyList(), value, branchToken.span)
        }
    }

    private fun parsePattern(): Pattern {
        val first = parseSinglePattern()
        if (!check(TokenKind.PIPE)) return first
        val alternatives = mutableListOf(first)
        while (match(TokenKind.PIPE)) {
            alternatives += parseSinglePattern()
        }
        for (alternative in alternatives) {
            if (alternative is Pattern.Binding || alternative is Pattern.Wildcard) {
                fail("Bindings and '_' cannot appear in an or-pattern", current())
            }
        }
        return Pattern.Or(alternatives, first.span)
    }

    private fun parseSinglePattern(): Pattern {
        val token = current()
        return when (token.kind) {
            TokenKind.INT_LITERAL, TokenKind.FLOAT_LITERAL, TokenKind.STRING_LITERAL -> parseLiteralPattern(token)
            TokenKind.MINUS -> parseNegativePattern(token)
            TokenKind.TRUE -> {
                advance()
                Pattern.Literal(RotValue.BoolValue(true), token.span)
            }
            TokenKind.FALSE -> {
                advance()
                Pattern.Literal(RotValue.BoolValue(false), token.span)
            }
            TokenKind.NULL -> {
                advance()
                Pattern.Literal(RotValue.NullValue, token.span)
            }
            TokenKind.IS -> {
                advance()
                Pattern.TypePattern(parseType(), token.span)
            }
            TokenKind.IDENT -> {
                advance()
                when {
                    token.lexeme == "_" -> Pattern.Wildcard(token.span)
                    check(TokenKind.IS) -> {
                        advance()
                        Pattern.Binding(token.lexeme, parseType(), token.span)
                    }
                    else -> Pattern.Binding(token.lexeme, null, token.span)
                }
            }
            else -> fail("Expected a match pattern but found ${describe(token)}", token)
        }
    }

    private fun parseLiteralPattern(token: Token): Pattern {
        advance()
        val value = token.literal ?: RotValue.UnitValue
        return if (value is RotValue.IntValue &&
            (check(TokenKind.DOT_DOT) || check(TokenKind.DOT_DOT_LT))
        ) {
            val inclusive = check(TokenKind.DOT_DOT)
            advance()
            val endToken = expect(TokenKind.INT_LITERAL, "an integer range end in pattern")
            val end =
                (endToken.literal as? RotValue.IntValue)?.value
                    ?: fail("Range pattern bounds must be integers", endToken)
            Pattern.Range(value.value, end, inclusive, token.span)
        } else {
            Pattern.Literal(value, token.span)
        }
    }

    private fun parseNegativePattern(token: Token): Pattern {
        advance()
        val number = current()
        return if (number.kind == TokenKind.INT_LITERAL) {
            advance()
            val magnitude = (number.literal as? RotValue.IntValue)?.value ?: 0
            if (check(TokenKind.DOT_DOT) || check(TokenKind.DOT_DOT_LT)) {
                val inclusive = check(TokenKind.DOT_DOT)
                advance()
                val endNegative = match(TokenKind.MINUS)
                val endToken = expect(TokenKind.INT_LITERAL, "an integer range end in pattern")
                val endMagnitude = (endToken.literal as? RotValue.IntValue)?.value ?: 0
                Pattern.Range(
                    -magnitude,
                    if (endNegative) -endMagnitude else endMagnitude,
                    inclusive,
                    token.span,
                )
            } else {
                Pattern.Literal(RotValue.IntValue(-magnitude), token.span)
            }
        } else if (number.kind == TokenKind.FLOAT_LITERAL) {
            advance()
            val magnitude = (number.literal as? RotValue.FloatValue)?.value ?: 0.0
            Pattern.Literal(RotValue.FloatValue(-magnitude), token.span)
        } else {
            fail("Expected a number after '-' in pattern", number)
        }
    }

    // -- expressions ----------------------------------------------------------

    private fun parseExpression(): Expr {
        val left = parsePipe()
        return when {
            check(TokenKind.DOT_DOT) && operatorContinuesLine() -> {
                val op = advance()
                Expr.Range(left, parsePipe(), inclusive = true, span = op.span)
            }
            check(TokenKind.DOT_DOT_LT) && operatorContinuesLine() -> {
                val op = advance()
                Expr.Range(left, parsePipe(), inclusive = false, span = op.span)
            }
            // Kotlin-style range words: `0 until 10`, `10 downTo 0`.
            isIdent("until") && operatorContinuesLine() -> {
                val op = advance()
                Expr.Range(left, parsePipe(), inclusive = false, span = op.span)
            }
            isIdent("downTo") && operatorContinuesLine() -> {
                val op = advance()
                Expr.Call(
                    "reverse",
                    listOf(Expr.Range(parsePipe(), left, inclusive = true, span = op.span)),
                    op.span,
                )
            }
            else -> left
        }
    }

    private fun parsePipe(): Expr {
        var left = parseInfix()
        while (check(TokenKind.PIPE_GT) && operatorContinuesLine()) {
            val op = advance()
            left =
                when {
                    check(TokenKind.FN) -> {
                        val lambda = parseLambda()
                        Expr.CallValue(lambda, listOf(left), op.span)
                    }
                    check(TokenKind.LBRACE) -> {
                        val lambda = parseBraceLambda()
                        Expr.CallValue(lambda, listOf(left), op.span)
                    }
                    check(TokenKind.IDENT) -> {
                        val name = advance()
                        val (args, names) =
                            if (check(TokenKind.LPAREN)) {
                                parseCallArguments()
                            } else {
                                emptyList<Expr>() to emptyList<String?>()
                            }
                        val trailing =
                            if (check(TokenKind.LBRACE) &&
                                current().span.line == tokens[pos - 1].span.line &&
                                !looksLikeMapLiteral()
                            ) {
                                listOf(parseBraceLambda())
                            } else {
                                emptyList()
                            }
                        Expr.Call(
                            name.lexeme,
                            listOf(left) + args + trailing,
                            name.span,
                            listOf(null) + names + trailing.map { null },
                        )
                    }
                    else -> fail("Expected a function name or lambda after '|>'")
                }
        }
        return left
    }

    /**
     * Infix calls: `1 plus 2`, `point distanceTo other`. Only names declared
     * with `infix fun` participate, and the operator must share a line with
     * the left operand so statement separation stays unambiguous.
     */
    private fun parseInfix(): Expr {
        var left = parseTernary()
        while (check(TokenKind.IDENT) &&
            current().lexeme in infixNames &&
            current().span.line == tokens[pos - 1].span.line
        ) {
            val op = advance()
            val right = parseTernary()
            left = Expr.Call(op.lexeme, listOf(left, right), op.span)
        }
        return left
    }

    /**
     * Binary operators must share a line with their left operand. Rotlang
     * has no semicolons, so this is what lets `when` branches and statements
     * end cleanly at a newline (`is Circle -> shape.radius` followed by
     * `is Empty -> ...` must not parse as `shape.radius is Empty`).
     * Continuation lines put the operator at the end of the previous line,
     * Kotlin-style: `val total = a +\n    b`.
     */
    private fun operatorContinuesLine(): Boolean = pos == 0 || current().span.line == tokens[pos - 1].span.line

    private fun parseTernary(): Expr {
        val condition = parseElvis()
        if (!check(TokenKind.QUESTION) || !operatorContinuesLine()) return condition
        val op = advance()
        val thenExpr = parseExpression()
        expect(TokenKind.COLON, "':' in ternary expression")
        val elseExpr = parseExpression()
        return Expr.Ternary(condition, thenExpr, elseExpr, op.span)
    }

    private fun parseElvis(): Expr {
        var left = parseOr()
        while (check(TokenKind.ELVIS) && operatorContinuesLine()) {
            val op = advance()
            left = Expr.Elvis(left, parseOr(), op.span)
        }
        return left
    }

    private fun parseOr(): Expr {
        var left = parseAnd()
        while (check(TokenKind.OR_OR) && operatorContinuesLine()) {
            val op = advance()
            left = Expr.Binary(BinaryOp.OR, left, parseAnd(), op.span)
        }
        return left
    }

    private fun parseAnd(): Expr {
        var left = parseBitOr()
        while (check(TokenKind.AND_AND) && operatorContinuesLine()) {
            val op = advance()
            left = Expr.Binary(BinaryOp.AND, left, parseBitOr(), op.span)
        }
        return left
    }

    private fun parseBitOr(): Expr {
        var left = parseBitXor()
        while (check(TokenKind.PIPE) && operatorContinuesLine()) {
            val op = advance()
            left = Expr.Binary(BinaryOp.BIT_OR, left, parseBitXor(), op.span)
        }
        return left
    }

    private fun parseBitXor(): Expr {
        var left = parseBitAnd()
        while (check(TokenKind.CARET) && operatorContinuesLine()) {
            val op = advance()
            left = Expr.Binary(BinaryOp.BIT_XOR, left, parseBitAnd(), op.span)
        }
        return left
    }

    private fun parseBitAnd(): Expr {
        var left = parseEquality()
        while (check(TokenKind.AMP) && operatorContinuesLine()) {
            val op = advance()
            left = Expr.Binary(BinaryOp.BIT_AND, left, parseEquality(), op.span)
        }
        return left
    }

    private fun parseEquality(): Expr {
        var left = parseComparison()
        while ((check(TokenKind.EQ_EQ) || check(TokenKind.NOT_EQ)) && operatorContinuesLine()) {
            val op = advance()
            val kind = if (op.kind == TokenKind.EQ_EQ) BinaryOp.EQ else BinaryOp.NE
            left = Expr.Binary(kind, left, parseComparison(), op.span)
        }
        return left
    }

    private fun parseComparison(): Expr {
        var left = parseShift()
        while (operatorContinuesLine()) {
            left =
                when (current().kind) {
                    TokenKind.LT, TokenKind.LT_EQ, TokenKind.GT, TokenKind.GT_EQ -> {
                        val op = advance()
                        val kind =
                            when (op.kind) {
                                TokenKind.LT -> BinaryOp.LT
                                TokenKind.LT_EQ -> BinaryOp.LE
                                TokenKind.GT -> BinaryOp.GT
                                else -> BinaryOp.GE
                            }
                        Expr.Binary(kind, left, parseShift(), op.span)
                    }
                    TokenKind.IN -> {
                        val op = advance()
                        val containerStart = parseShift()
                        val container =
                            when {
                                check(TokenKind.DOT_DOT) -> {
                                    val rangeOp = advance()
                                    Expr.Range(
                                        containerStart,
                                        parseShift(),
                                        inclusive = true,
                                        span = rangeOp.span,
                                    )
                                }
                                check(TokenKind.DOT_DOT_LT) -> {
                                    val rangeOp = advance()
                                    Expr.Range(
                                        containerStart,
                                        parseShift(),
                                        inclusive = false,
                                        span = rangeOp.span,
                                    )
                                }
                                isIdent("until") -> {
                                    val rangeOp = advance()
                                    Expr.Range(
                                        containerStart,
                                        parseShift(),
                                        inclusive = false,
                                        span = rangeOp.span,
                                    )
                                }
                                else -> containerStart
                            }
                        Expr.Binary(BinaryOp.IN, left, container, op.span)
                    }
                    TokenKind.IS -> {
                        val op = advance()
                        Expr.IsType(left, parseType(), op.span)
                    }
                    TokenKind.BANG -> {
                        if (peekAt(1).kind != TokenKind.IS &&
                            peekAt(1).kind != TokenKind.IN
                        ) {
                            return left
                        }
                        // Kotlin-style negated tests: `x !is Circle`
                        // and `x !in list` desugar to `!(x is Circle)`
                        // / `!(x in list)`, so checker narrowing and
                        // every backend see the plain forms.
                        val op = advance()
                        if (check(TokenKind.IS)) {
                            advance()
                            Expr.Unary(
                                UnaryOp.NOT,
                                Expr.IsType(left, parseType(), op.span),
                                op.span,
                            )
                        } else {
                            advance() // in
                            Expr.Unary(
                                UnaryOp.NOT,
                                Expr.Binary(
                                    BinaryOp.IN,
                                    left,
                                    parseShift(),
                                    op.span,
                                ),
                                op.span,
                            )
                        }
                    }
                    else -> return left
                }
        }
        return left
    }

    private fun parseShift(): Expr {
        var left = parseAdditive()
        while ((check(TokenKind.SHL) || check(TokenKind.SHR)) && operatorContinuesLine()) {
            val op = advance()
            val kind = if (op.kind == TokenKind.SHL) BinaryOp.SHL else BinaryOp.SHR
            left = Expr.Binary(kind, left, parseAdditive(), op.span)
        }
        return left
    }

    private fun parseAdditive(): Expr {
        var left = parseMultiplicative()
        while ((check(TokenKind.PLUS) || check(TokenKind.MINUS)) && operatorContinuesLine()) {
            val op = advance()
            val kind = if (op.kind == TokenKind.PLUS) BinaryOp.ADD else BinaryOp.SUB
            left = Expr.Binary(kind, left, parseMultiplicative(), op.span)
        }
        return left
    }

    private fun parseMultiplicative(): Expr {
        var left = parsePower()
        while ((check(TokenKind.STAR) || check(TokenKind.SLASH) || check(TokenKind.PERCENT)) &&
            operatorContinuesLine()
        ) {
            val op = advance()
            val kind =
                when (op.kind) {
                    TokenKind.STAR -> BinaryOp.MUL
                    TokenKind.SLASH -> BinaryOp.DIV
                    else -> BinaryOp.MOD
                }
            left = Expr.Binary(kind, left, parsePower(), op.span)
        }
        return left
    }

    private fun parsePower(): Expr {
        val base = parseUnary()
        if (!check(TokenKind.STAR_STAR) || !operatorContinuesLine()) return base
        val op = advance()
        return Expr.Binary(BinaryOp.POW, base, parsePower(), op.span)
    }

    private fun parseUnary(): Expr {
        val token = current()
        return when (token.kind) {
            TokenKind.MINUS -> {
                advance()
                Expr.Unary(UnaryOp.NEG, parseUnary(), token.span)
            }
            TokenKind.BANG -> {
                advance()
                Expr.Unary(UnaryOp.NOT, parseUnary(), token.span)
            }
            TokenKind.TILDE -> {
                advance()
                Expr.Unary(UnaryOp.BIT_NOT, parseUnary(), token.span)
            }
            else -> parsePostfix()
        }
    }

    /** Parses `(args)` returning expressions and parallel argument names. */
    private fun parseCallArguments(): Pair<List<Expr>, List<String?>> {
        expect(TokenKind.LPAREN, "'(' before call arguments")
        val arguments = mutableListOf<Expr>()
        val names = mutableListOf<String?>()
        if (!check(TokenKind.RPAREN)) {
            while (true) {
                if (check(TokenKind.IDENT) && peekAt(1).kind == TokenKind.ASSIGN) {
                    names += advance().lexeme
                    advance() // =
                } else {
                    names += null
                }
                val savedTrailing = noTrailingLambda
                noTrailingLambda = 0
                try {
                    arguments += parseExpression()
                } finally {
                    noTrailingLambda = savedTrailing
                }
                if (!match(TokenKind.COMMA)) break
                if (check(TokenKind.RPAREN)) break
            }
        }
        expect(TokenKind.RPAREN, "')' after call arguments")
        return arguments to names
    }

    private fun parsePostfix(): Expr {
        var expr = parsePrimary()
        while (true) {
            expr =
                when {
                    check(TokenKind.LPAREN) -> {
                        val (arguments, names) = parseCallArguments()
                        val variable = expr as? Expr.Variable
                        if (variable != null) {
                            Expr.Call(variable.name, arguments, variable.span, names)
                        } else {
                            Expr.CallValue(expr, arguments, expr.span, names)
                        }
                    }
                    check(TokenKind.LBRACKET) -> {
                        val bracket = advance()
                        val index = parseExpression()
                        expect(TokenKind.RBRACKET, "']' after index")
                        Expr.Index(expr, index, bracket.span)
                    }
                    check(TokenKind.QUESTION_DOT) -> {
                        val op = advance()
                        if (check(TokenKind.LBRACKET)) {
                            advance()
                            val index = parseExpression()
                            expect(TokenKind.RBRACKET, "']' after safe index")
                            Expr.SafeIndex(expr, index, op.span)
                        } else {
                            val field = expect(TokenKind.IDENT, "a field name after '?.'")
                            Expr.SafeField(expr, field.lexeme, field.span)
                        }
                    }
                    check(TokenKind.DOT) -> {
                        advance()
                        val field = expect(TokenKind.IDENT, "a field name after '.'")
                        Expr.Field(expr, field.lexeme, field.span)
                    }
                    // Trailing lambda, the DSL workhorse:
                    // `enemy(100.0, 50.0) { setHealth(it, 60.0) }`,
                    // `scene("menu") { drawText(...) }`, `repeat(3) { ... }`.
                    // The brace must share the callee's line so a following
                    // block statement is never swallowed.
                    check(TokenKind.LBRACE) &&
                        noTrailingLambda == 0 &&
                        current().span.line == tokens[pos - 1].span.line &&
                        (
                            expr is Expr.Call ||
                                expr is Expr.CallValue ||
                                expr is Expr.Variable ||
                                expr is Expr.Field
                        ) -> {
                        val lambda = parseBraceLambda()
                        when (expr) {
                            is Expr.Call ->
                                expr.copy(
                                    arguments = expr.arguments + lambda,
                                    argumentNames =
                                        if (expr.argumentNames.isEmpty()) {
                                            emptyList()
                                        } else {
                                            expr.argumentNames + null
                                        },
                                )
                            is Expr.Variable ->
                                Expr.Call(expr.name, listOf(lambda), expr.span)
                            else -> Expr.CallValue(expr, listOf(lambda), expr.span)
                        }
                    }
                    else -> return expr
                }
        }
    }

    private fun parseLambda(suspend: Boolean = false): Expr.Lambda {
        val token = advance() // fn
        val parameters = parseParameters()
        val richReturn = if (match(TokenKind.ARROW)) parseType() else null
        val body =
            if (match(TokenKind.FAT_ARROW)) {
                listOf(Stmt.Return(parseExpression(), token.span))
            } else {
                parseBlock()
            }
        return Expr.Lambda(
            parameters,
            richReturn?.erased(),
            body,
            token.span,
            richReturn,
            suspend = suspend,
        )
    }

    /**
     * True when the upcoming `{` starts a map literal rather than a brace
     * lambda: `{}` (empty map in expression position), `{...spread}`,
     * `{"key": v}`, `{[key]: v}`, or `{key: v}` where the entry is not a
     * typed lambda parameter list (`{ x: Int -> ... }`).
     */
    private fun looksLikeMapLiteral(): Boolean {
        if (!check(TokenKind.LBRACE)) return false
        val next = peekAt(1)
        return when (next.kind) {
            TokenKind.RBRACE, TokenKind.ELLIPSIS -> true
            // `{[key]: v}` is a computed-key map, but `{ [a, b] }` is a
            // lambda returning a list: only a colon after the closing
            // bracket makes it a map.
            TokenKind.LBRACKET -> {
                var depth = 0
                var offset = 1
                var colonAfterBracket = false
                while (true) {
                    val kind = peekAt(offset).kind
                    if (kind == TokenKind.EOF) break
                    if (kind == TokenKind.LBRACKET) depth++
                    if (kind == TokenKind.RBRACKET) {
                        depth--
                        if (depth == 0) {
                            colonAfterBracket =
                                peekAt(offset + 1).kind == TokenKind.COLON
                            break
                        }
                    }
                    offset++
                }
                colonAfterBracket
            }
            TokenKind.STRING_LITERAL -> peekAt(2).kind == TokenKind.COLON
            TokenKind.IDENT -> peekAt(2).kind == TokenKind.COLON && !looksLikeBraceLambda()
            else -> false
        }
    }

    /** True when `{` opens a lambda with explicit parameters: `{ x, y: Int -> ... }`. */
    private fun looksLikeBraceLambda(): Boolean {
        if (!check(TokenKind.LBRACE)) return false
        val save = pos
        val saveGreater = pendingGreater
        val result =
            try {
                advance() // {
                parseBraceLambdaParameters()
                check(TokenKind.ARROW)
            } catch (failure: ParseFailure) {
                false
            }
        pos = save
        pendingGreater = saveGreater
        return result
    }

    private fun parseBraceLambdaParameters(): List<Parameter> {
        val parameters = mutableListOf<Parameter>()
        while (true) {
            val name = expect(TokenKind.IDENT, "a lambda parameter name")
            val rich = if (match(TokenKind.COLON)) parseType() else null
            parameters +=
                Parameter(name.lexeme, rich?.erased(), name.span, richType = rich)
            if (!match(TokenKind.COMMA)) break
        }
        return parameters
    }

    /** Single-expression if/else chain as a ternary, or null. */
    private fun ifExpressionOf(statement: Stmt.If): Expr? {
        fun branchValue(body: List<Stmt>): Expr? =
            when (val only = body.singleOrNull()) {
                is Stmt.Expression -> only.expr
                is Stmt.Return -> only.value
                is Stmt.If -> ifExpressionOf(only)
                else -> null
            }
        val thenExpr = branchValue(statement.thenBody) ?: return null
        val elseExpr = branchValue(statement.elseBody) ?: return null
        return Expr.Ternary(statement.condition, thenExpr, elseExpr, statement.span)
    }

    /**
     * Kotlin-style brace lambda: `{ x: Int -> x * 2 }`, `{ setHealth(it, 9.0) }`.
     * With no declared parameters the single argument is `it`, and `this`
     * aliases the first parameter in both forms — that alias is what makes
     * receiver DSLs read cleanly:
     * `enemy(10.0, 20.0) { this.hp = 60.0 }` over a scope map, or
     * `configure(id) { setSprite(it, "bat") }` over an entity id.
     * The last expression statement is the lambda's value.
     */
    private fun parseBraceLambda(suspend: Boolean = false): Expr.Lambda {
        // `{ hp: 30, sprite: "bat" }` in lambda position returns the map:
        // the DSL-scope shape. (In expression position it is a map literal.)
        if (looksLikeMapLiteral() && peekAt(1).kind != TokenKind.RBRACE) {
            val token = current()
            val map = parseMapLiteral()
            return Expr.Lambda(
                listOf(Parameter("it", null, token.span)),
                null,
                listOf(Stmt.Return(map, token.span)),
                token.span,
                null,
                suspend = suspend,
            )
        }
        val token = advance() // {
        val parameters =
            if (looksLikeBraceLambdaParametersAhead()) {
                val parsed = parseBraceLambdaParameters()
                expect(TokenKind.ARROW, "'->' after lambda parameters")
                parsed
            } else {
                listOf(Parameter("it", null, token.span))
            }
        val statements = mutableListOf<Stmt>()
        while (!check(TokenKind.RBRACE)) {
            if (check(TokenKind.EOF)) fail("Expected '}' to close lambda but found end of input")
            skipSemicolons()
            if (check(TokenKind.RBRACE)) break
            val statement = parseStatement()
            if (statement is Stmt.Block && statement.transparent) {
                statements += statement.body
            } else {
                statements += statement
            }
        }
        advance() // }
        val body = mutableListOf<Stmt>()
        if (parameters.none { it.name == "this" }) {
            body +=
                Stmt.Declare(
                    "this",
                    false,
                    null,
                    Expr.Variable(parameters.first().name, token.span),
                    token.span,
                )
        }
        body += statements
        val last = body.lastOrNull()
        if (last is Stmt.Expression) {
            body[body.size - 1] = Stmt.Return(last.expr, last.span)
        } else if (last is Stmt.If) {
            // Kotlin lambda value: `{ if (c) { a } else { b } }` is
            // the if-expression, not a Unit statement.
            ifExpressionOf(last)?.let { expr ->
                body[body.size - 1] = Stmt.Return(expr, last.span)
            }
        }
        return Expr.Lambda(parameters, null, body, token.span, null, suspend = suspend)
    }

    /** Speculative check for `params ->` at the current position (after `{`). */
    private fun looksLikeBraceLambdaParametersAhead(): Boolean {
        if (!check(TokenKind.IDENT)) return false
        val save = pos
        val saveGreater = pendingGreater
        val result =
            try {
                parseBraceLambdaParameters()
                check(TokenKind.ARROW)
            } catch (failure: ParseFailure) {
                false
            }
        pos = save
        pendingGreater = saveGreater
        return result
    }

    /**
     * `if` as an expression, Kotlin-style:
     * `val label = if (hp > 0) { "alive" } else { "dead" }`.
     * Single-expression branches desugar to a ternary; statement branches
     * run as an immediately-invoked lambda whose last expression is the value.
     */
    private fun parseIfExpression(): Expr {
        val token = advance() // if
        val condition = parseCondition()
        val thenBody =
            if (check(TokenKind.LBRACE)) {
                parseBlock()
            } else {
                listOf(
                    Stmt.Expression(parseExpression(), token.span),
                )
            }
        val elseBody =
            if (match(TokenKind.ELSE)) {
                when {
                    check(TokenKind.IF) ->
                        listOf(
                            Stmt.Expression(parseIfExpression(), token.span),
                        )
                    check(TokenKind.LBRACE) -> parseBlock()
                    else -> listOf(Stmt.Expression(parseExpression(), token.span))
                }
            } else {
                emptyList()
            }

        fun branchValue(body: List<Stmt>): Expr? =
            (body.singleOrNull() as? Stmt.Expression)?.expr
                ?: (body.singleOrNull() as? Stmt.Return)?.value
        val thenValue = branchValue(thenBody)
        val elseValue = branchValue(elseBody)
        if (thenValue != null && (elseValue != null || elseBody.isEmpty())) {
            return Expr.Ternary(
                condition,
                thenValue,
                elseValue ?: Expr.Literal(RotValue.UnitValue, token.span),
                token.span,
            )
        }

        fun branchLambda(body: List<Stmt>): Expr.Lambda {
            val statements = body.toMutableList()
            val last = statements.lastOrNull()
            if (last is Stmt.Expression) {
                statements[statements.size - 1] = Stmt.Return(last.expr, last.span)
            }
            return Expr.Lambda(emptyList(), null, statements, token.span, null)
        }
        return Expr.Ternary(
            condition,
            Expr.CallValue(branchLambda(thenBody), emptyList(), token.span),
            Expr.CallValue(branchLambda(elseBody), emptyList(), token.span),
            token.span,
        )
    }

    private fun parsePrimary(): Expr {
        val token = current()
        return when (token.kind) {
            TokenKind.INT_LITERAL, TokenKind.FLOAT_LITERAL, TokenKind.STRING_LITERAL -> {
                advance()
                Expr.Literal(token.literal ?: RotValue.UnitValue, token.span)
            }
            TokenKind.TRUE -> {
                advance()
                Expr.Literal(RotValue.BoolValue(true), token.span)
            }
            TokenKind.FALSE -> {
                advance()
                Expr.Literal(RotValue.BoolValue(false), token.span)
            }
            TokenKind.NULL -> {
                advance()
                Expr.Literal(RotValue.NullValue, token.span)
            }
            TokenKind.IDENT -> {
                if (token.lexeme == "suspend" &&
                    (peekAt(1).kind == TokenKind.LBRACE || peekAt(1).kind == TokenKind.FN)
                ) {
                    advance() // suspend
                    if (check(TokenKind.FN)) {
                        parseLambda(suspend = true)
                    } else {
                        parseBraceLambda(suspend = true)
                    }
                } else {
                    advance()
                    Expr.Variable(token.lexeme, token.span)
                }
            }
            TokenKind.FN -> parseLambda()
            TokenKind.MATCH -> parseMatchExpression()
            TokenKind.IF -> parseIfExpression()
            TokenKind.LPAREN -> {
                advance()
                val savedTrailing = noTrailingLambda
                noTrailingLambda = 0
                val inner =
                    try {
                        parseExpression()
                    } finally {
                        noTrailingLambda = savedTrailing
                    }
                expect(TokenKind.RPAREN, "')' after expression")
                inner
            }
            TokenKind.LBRACKET -> parseListLiteral()
            TokenKind.LBRACE ->
                if (looksLikeMapLiteral()) parseMapLiteral() else parseBraceLambda()
            else -> fail("Expected an expression but found ${describe(token)}", token)
        }
    }

    private fun parseListLiteral(): Expr {
        val token = advance() // [
        val elements = mutableListOf<Expr>()
        if (!check(TokenKind.RBRACKET)) {
            while (true) {
                if (check(TokenKind.ELLIPSIS)) {
                    val spread = advance()
                    elements += Expr.Spread(parseExpression(), spread.span)
                } else {
                    elements += parseExpression()
                }
                if (!match(TokenKind.COMMA)) break
                if (check(TokenKind.RBRACKET)) break
            }
        }
        expect(TokenKind.RBRACKET, "']' after list elements")
        return Expr.ListLiteral(elements, token.span)
    }

    private fun parseMapLiteral(): Expr {
        val token = advance() // {
        val entries = mutableListOf<Expr.MapEntry>()
        if (!check(TokenKind.RBRACE)) {
            while (true) {
                val entryToken = current()
                when {
                    check(TokenKind.ELLIPSIS) -> {
                        advance()
                        entries +=
                            Expr.MapEntry(
                                null,
                                null,
                                Expr.Spread(parseExpression(), entryToken.span),
                                entryToken.span,
                            )
                    }
                    check(TokenKind.STRING_LITERAL) && peekAt(1).kind == TokenKind.COLON -> {
                        val key = stringLiteral(advance())
                        advance() // :
                        entries += Expr.MapEntry(key, null, parseExpression(), entryToken.span)
                    }
                    check(TokenKind.IDENT) && peekAt(1).kind == TokenKind.COLON -> {
                        val key = advance().lexeme
                        advance() // :
                        entries += Expr.MapEntry(key, null, parseExpression(), entryToken.span)
                    }
                    check(TokenKind.LBRACKET) -> {
                        advance()
                        val keyExpr = parseExpression()
                        expect(TokenKind.RBRACKET, "']' after computed map key")
                        expect(TokenKind.COLON, "':' after computed map key")
                        entries += Expr.MapEntry(null, keyExpr, parseExpression(), entryToken.span)
                    }
                    else ->
                        fail(
                            "Expected a map entry: \"key\": value, key: value, [expr]: value or ...map",
                        )
                }
                if (!match(TokenKind.COMMA)) break
                if (check(TokenKind.RBRACE)) break
            }
        }
        expect(TokenKind.RBRACE, "'}' after map entries")
        return Expr.MapLiteral(entries, token.span)
    }

    // -- Kotlin-style type declarations ---------------------------------------
    //
    // data/sealed/enum/object values are tagged maps at runtime; declarations
    // desugar to constructor functions, singleton globals and generated
    // dispatchers (`__rot_` prefix, reserved). Metadata lands in
    // [Program.types] for checker exhaustiveness and tooling.

    private fun parseTypeParameters(): List<String> {
        if (!check(TokenKind.LT)) return emptyList()
        advance()
        val parameters = mutableListOf<String>()
        while (true) {
            if (isIdent("out") || check(TokenKind.IN)) advance()
            parameters += expect(TokenKind.IDENT, "a type parameter name").lexeme
            when {
                match(TokenKind.COMMA) -> Unit
                consumeGreater() -> break
                else -> fail("Expected ',' or '>' in type parameters")
            }
        }
        return parameters
    }

    /** Constructor fields: `(val name: String, var hp: Int = 100, speed: Float = 90.0)`. */
    private fun parseConstructorFields(): List<TypeField> {
        expect(TokenKind.LPAREN, "'(' before constructor fields")
        val fields = mutableListOf<TypeField>()
        if (!check(TokenKind.RPAREN)) {
            while (true) {
                val mutable =
                    when {
                        check(TokenKind.VAR) -> {
                            advance()
                            true
                        }
                        check(TokenKind.LET) -> {
                            advance()
                            false
                        }
                        else -> false
                    }
                val name = expect(TokenKind.IDENT, "a field name")
                val rich = if (match(TokenKind.COLON)) parseType() else null
                val default = if (match(TokenKind.ASSIGN)) parseExpression() else null
                fields += TypeField(name.lexeme, mutable, rich, name.span, default)
                if (!match(TokenKind.COMMA)) break
                if (check(TokenKind.RPAREN)) break
            }
        }
        expect(TokenKind.RPAREN, "')' after constructor fields")
        return fields
    }

    private fun parseSupertype(): String? {
        if (!match(TokenKind.COLON)) return null
        return expect(TokenKind.IDENT, "a supertype name after ':'").lexeme
    }

    /**
     * `data class Player(val name: String, var hp: Int = 100) : Entity { ... }`
     * Generates the constructor (tagged map), registers metadata, and turns
     * body methods/companion functions into generated functions. Equality is
     * structural (map equality), `copy`/`toString`/`componentN` dispatch on
     * the type tag, `hashCode()` is the stable structural hash.
     */
    private fun parseDataClass(
        functions: MutableList<FunctionDecl>,
        exported: Boolean,
        sealedParent: String?,
    ) {
        val token = advance() // data (or class)
        if (token.lexeme == "data") {
            if (!isIdent("class")) fail("Expected 'class' after 'data'")
            advance()
        }
        val name = expect(TokenKind.IDENT, "a class name").lexeme
        val typeParameters = parseTypeParameters()
        val fields = if (check(TokenKind.LPAREN)) parseConstructorFields() else emptyList()
        val supertype = parseSupertype() ?: sealedParent
        val bodyFields = mutableListOf<TypeField>()
        val methods = mutableListOf<FunctionDecl>()
        val companionMethods = mutableListOf<FunctionDecl>()
        if (check(TokenKind.LBRACE)) {
            parseClassBody(
                name,
                constructorFields = fields,
                bodyFields = bodyFields,
                methods = methods,
                companionMethods = companionMethods,
                functions = functions,
            )
        }
        val allFields = fields + bodyFields
        val decl =
            TypeDecl(
                name = name,
                kind = TypeDeclKind.DATA_CLASS,
                fields = allFields,
                supertype = supertype,
                typeParameters = typeParameters,
                span = token.span,
                methods = methods,
                companionMethods = companionMethods,
            )
        typeDecls += decl
        dataTypes[name] = decl
        declaredTypeNames += name
        val entries = mutableListOf<Expr.MapEntry>()
        entries +=
            Expr.MapEntry(
                "type",
                null,
                Expr.Literal(RotValue.StringValue(name), token.span),
                token.span,
            )
        if (supertype != null) {
            entries +=
                Expr.MapEntry(
                    "\$super",
                    null,
                    Expr.Literal(RotValue.StringValue(supertype), token.span),
                    token.span,
                )
        }
        for (field in fields) {
            entries +=
                Expr.MapEntry(
                    field.name,
                    null,
                    Expr.Variable(field.name, field.span),
                    field.span,
                )
        }
        for (field in bodyFields) {
            entries +=
                Expr.MapEntry(
                    field.name,
                    null,
                    field.defaultValue ?: Expr.Literal(RotValue.NullValue, field.span),
                    field.span,
                )
        }
        val returnType: TypeExpr =
            if (typeParameters.isEmpty()) {
                TypeExpr.Named(name)
            } else {
                TypeExpr.Generic(name, typeParameters.map { TypeExpr.Variable(it) })
            }
        functions +=
            FunctionDecl(
                name = name,
                parameters =
                    fields.map { field ->
                        Parameter(
                            field.name,
                            field.richType?.erased(),
                            field.span,
                            richType = field.richType,
                            defaultValue = field.defaultValue,
                        )
                    },
                returnTypeAnnotation = RotType.MAP,
                body =
                    listOf(
                        Stmt.Return(
                            Expr.MapLiteral(entries, token.span),
                            token.span,
                        ),
                    ),
                span = token.span,
                typeParameters = typeParameters,
                richReturnType = returnType,
                exported = exported,
            )
    }

    /** Body of a data/enum/object declaration: methods, companion, properties. */
    private fun parseClassBody(
        typeName: String,
        isObjectBody: Boolean = false,
        constructorFields: List<TypeField>,
        bodyFields: MutableList<TypeField>,
        methods: MutableList<FunctionDecl>,
        companionMethods: MutableList<FunctionDecl>,
        functions: MutableList<FunctionDecl>,
    ) {
        expect(TokenKind.LBRACE, "'{' to start class body")
        // Methods are lowered after the whole body is parsed, so a
        // method may reference a property declared below it
        // (`fun play() { plays += 1 }` before `var plays = 0`),
        // matching Kotlin member order independence.
        val pendingMethods = mutableListOf<FunctionDecl>()
        while (!check(TokenKind.RBRACE)) {
            if (check(TokenKind.EOF)) fail("Expected '}' to close class body")
            skipSemicolons()
            if (check(TokenKind.RBRACE)) break
            when {
                check(TokenKind.FN) || (isIdent("suspend") && peekAt(1).kind == TokenKind.FN) -> {
                    val methodSuspend = isIdent("suspend")
                    if (methodSuspend) advance()
                    val method = parseFunction(exported = false, suspend = methodSuspend)
                    methods += method
                    methodNames += method.name
                    pendingMethods += method
                }
                isIdent("companion") && isIdentAt(1, "object") -> {
                    advance()
                    advance()
                    expect(TokenKind.LBRACE, "'{' to start companion object")
                    while (!check(TokenKind.RBRACE)) {
                        skipSemicolons()
                        if (check(TokenKind.RBRACE)) break
                        val companionSuspend = isIdent("suspend") && peekAt(1).kind == TokenKind.FN
                        if (companionSuspend) advance()
                        if (!check(TokenKind.FN)) fail("Only 'fun' declarations go in a companion object")
                        val companion = parseFunction(exported = false, suspend = companionSuspend)
                        companionMethods += companion
                        companionFunctions.getOrPut(typeName) { mutableSetOf() } += companion.name
                        functions +=
                            companion.copy(name = "__rot_companion_${typeName}_${companion.name}")
                    }
                    advance() // }
                }
                check(TokenKind.LET) || check(TokenKind.VAR) -> {
                    val mutable = check(TokenKind.VAR)
                    advance()
                    val fieldName = expect(TokenKind.IDENT, "a property name")
                    val rich = if (match(TokenKind.COLON)) parseType() else null
                    expect(TokenKind.ASSIGN, "'=' with a property initializer")
                    val initializer = parseExpression()
                    bodyFields +=
                        TypeField(
                            fieldName.lexeme,
                            mutable,
                            rich,
                            fieldName.span,
                            initializer,
                            constructorField = false,
                        )
                }
                else -> fail("Expected 'fun', 'companion object', 'val' or 'var' in class body")
            }
        }
        advance() // }
        for (method in pendingMethods) {
            functions +=
                methodFunction(
                    typeName,
                    method,
                    constructorFields + bodyFields,
                    singletonName = if (isObjectBody) typeName else null,
                )
        }
    }

    /**
     * Turns a class-body method into a generated function taking `this`
     * first. Bare field references inside the body resolve to `this.field`
     * (unless shadowed by a parameter/local), Kotlin-style.
     */
    private fun methodFunction(
        typeName: String,
        method: FunctionDecl,
        fields: List<TypeField>,
        singletonName: String? = null,
    ): FunctionDecl {
        val fieldNames = fields.map { it.name }.toSet() + setOf("type", "name", "ordinal")
        val bound = method.parameters.map { it.name }.toMutableSet()
        AstWalk.forEachStmt(Program(emptyList(), method.body)) { statement ->
            when (statement) {
                is Stmt.Declare -> bound += statement.name
                is Stmt.For -> bound += statement.name
                else -> Unit
            }
        }
        val rewrittenBody =
            AstWalk.transformStatements(
                method.body,
                exprHook = { expr ->
                    if (expr is Expr.Variable && expr.name in fieldNames && expr.name !in bound) {
                        Expr.Field(
                            Expr.Variable(singletonName ?: "this", expr.span),
                            expr.name,
                            expr.span,
                        )
                    } else {
                        expr
                    }
                },
                stmtHook = { statement ->
                    if (statement is Stmt.Assign &&
                        statement.name in fieldNames &&
                        statement.name !in bound
                    ) {
                        Stmt.AssignField(
                            singletonName ?: "this",
                            statement.name,
                            statement.value,
                            statement.span,
                        )
                    } else {
                        statement
                    }
                },
            )
        return method.copy(
            name = "__rot_method_${typeName}_${method.name}",
            parameters =
                listOf(
                    Parameter(
                        "this",
                        RotType.MAP,
                        method.span,
                        richType = TypeExpr.Named(typeName),
                    ),
                ) + method.parameters,
            body = rewrittenBody,
        )
    }

    /** `sealed class Shape { data class Circle(...) : Shape; object Empty : Shape }` */
    private fun parseSealed(
        functions: MutableList<FunctionDecl>,
        exported: Boolean,
    ) {
        val token = advance() // sealed
        val kindToken = advance() // class / interface
        val name = expect(TokenKind.IDENT, "a sealed type name").lexeme
        val typeParameters = parseTypeParameters()
        declaredTypeNames += name
        val declIndex = typeDecls.size
        typeDecls +=
            TypeDecl(
                name = name,
                kind =
                    if (kindToken.lexeme == "interface") {
                        TypeDeclKind.SEALED_INTERFACE
                    } else {
                        TypeDeclKind.SEALED_CLASS
                    },
                typeParameters = typeParameters,
                span = token.span,
            )
        expect(TokenKind.LBRACE, "'{' to start sealed variants")
        val body = mutableListOf<Stmt>()
        while (!check(TokenKind.RBRACE)) {
            if (check(TokenKind.EOF)) fail("Expected '}' to close sealed declaration")
            skipSemicolons()
            if (check(TokenKind.RBRACE)) break
            when {
                isIdent("data") && isIdentAt(1, "class") ->
                    parseDataClass(functions, exported = exported, sealedParent = name)
                isIdent("class") && peekAt(1).kind == TokenKind.IDENT ->
                    parseDataClass(functions, exported = exported, sealedParent = name)
                isIdent("object") && peekAt(1).kind == TokenKind.IDENT ->
                    parseObject(functions, body, exported = exported, sealedParent = name)
                else -> fail("Sealed variants must be 'data class', 'class' or 'object' declarations")
            }
        }
        advance() // }
        // Object variants declared a singleton global into the local body;
        // hoist those declares into the program via generated globals.
        generatedGlobals += body
        check(declIndex < typeDecls.size)
    }

    /**
     * `enum class Kind(val score: Int) { BAT(10), BRUTE(50) }`
     * Entries are tagged maps `{type, name, ordinal, ...fields}` reachable
     * as `Kind.BAT`; `Kind.values()` / `Kind.valueOf("BAT")` / `Kind.entries`
     * are generated. `when` over an enum is exhaustiveness-checked.
     */
    @Suppress("CyclomaticComplexMethod", "LongMethod") // exhaustive syntax dispatch
    private fun parseEnum(
        functions: MutableList<FunctionDecl>,
        body: MutableList<Stmt>,
        exported: Boolean,
    ) {
        val token = advance() // enum
        advance() // class
        val name = expect(TokenKind.IDENT, "an enum name").lexeme
        val fields = if (check(TokenKind.LPAREN)) parseConstructorFields() else emptyList()
        parseSupertype()
        declaredTypeNames += name
        expect(TokenKind.LBRACE, "'{' to start enum entries")
        val entryNames = mutableListOf<String>()
        val entryArgExprs = mutableListOf<List<Expr>>()
        while (!check(TokenKind.RBRACE) &&
            !check(TokenKind.FN) &&
            !isIdent("companion") &&
            !(isIdent("suspend") && peekAt(1).kind == TokenKind.FN)
        ) {
            skipSemicolons()
            if (check(TokenKind.RBRACE) ||
                check(TokenKind.FN) ||
                isIdent("companion") ||
                (isIdent("suspend") && peekAt(1).kind == TokenKind.FN)
            ) {
                break
            }
            val entry = expect(TokenKind.IDENT, "an enum entry name")
            entryNames += entry.lexeme
            val args = mutableListOf<Expr>()
            if (match(TokenKind.LPAREN)) {
                if (!check(TokenKind.RPAREN)) {
                    while (true) {
                        args += parseExpression()
                        if (!match(TokenKind.COMMA)) break
                    }
                }
                expect(TokenKind.RPAREN, "')' after enum entry arguments")
            }
            entryArgExprs += args
            if (!match(TokenKind.COMMA)) {
                skipSemicolons()
                break
            }
        }
        skipSemicolons()
        val methods = mutableListOf<FunctionDecl>()
        val companionMethods = mutableListOf<FunctionDecl>()
        val bodyFields = mutableListOf<TypeField>()
        if (!check(TokenKind.RBRACE)) {
            // Methods after the entries, Kotlin-style (no extra braces).
            while (!check(TokenKind.RBRACE)) {
                skipSemicolons()
                if (check(TokenKind.RBRACE)) break
                when {
                    check(TokenKind.FN) ||
                        (isIdent("suspend") && peekAt(1).kind == TokenKind.FN) -> {
                        val methodSuspend = isIdent("suspend")
                        if (methodSuspend) advance()
                        val method = parseFunction(exported = false, suspend = methodSuspend)
                        methods += method
                        methodNames += method.name
                        functions += methodFunction(name, method, fields)
                    }
                    isIdent("companion") && isIdentAt(1, "object") -> {
                        advance()
                        advance()
                        expect(TokenKind.LBRACE, "'{' to start companion object")
                        while (!check(TokenKind.RBRACE)) {
                            skipSemicolons()
                            if (check(TokenKind.RBRACE)) break
                            val companionSuspend =
                                isIdent("suspend") && peekAt(1).kind == TokenKind.FN
                            if (companionSuspend) advance()
                            if (!check(TokenKind.FN)) {
                                fail("Only 'fun' declarations go in a companion object")
                            }
                            val companion =
                                parseFunction(exported = false, suspend = companionSuspend)
                            companionMethods += companion
                            companionFunctions.getOrPut(name) { mutableSetOf() } += companion.name
                            functions +=
                                companion.copy(name = "__rot_companion_${name}_${companion.name}")
                        }
                        advance() // }
                    }
                    else -> fail("Expected 'fun' or 'companion object' after enum entries")
                }
            }
        }
        advance() // }
        val entryValues =
            entryNames.mapIndexed { ordinal, entryName ->
                val values = LinkedHashMap<String, RotValue>()
                values["type"] = RotValue.StringValue(name)
                values["name"] = RotValue.StringValue(entryName)
                values["ordinal"] = RotValue.IntValue(ordinal.toLong())
                fields.forEachIndexed { index, field ->
                    literalValue(entryArgExprs[ordinal].getOrNull(index))
                        ?.let { values[field.name] = it }
                }
                values
            }
        enumEntryValues[name] = entryValues
        val decl =
            TypeDecl(
                name = name,
                kind = TypeDeclKind.ENUM_CLASS,
                fields = fields,
                enumEntries = entryNames,
                span = token.span,
                methods = methods,
                companionMethods = companionMethods,
                enumEntryValues = entryValues,
            )
        typeDecls += decl
        val entries = enumEntriesLiteral(name, entryNames, entryArgExprs, fields, token)
        body +=
            Stmt.Declare(
                name,
                false,
                RotType.MAP,
                Expr.MapLiteral(entries, token.span),
                token.span,
                // Typed as the enum itself so `Kind.BAT` is a Kind and
                // `Kind.NOPE` fails at compile time, not at runtime.
                richType = TypeExpr.Named(name),
                exported = exported,
            )
    }

    /** Map literal holding every enum entry as a tagged map. */
    private fun enumEntriesLiteral(
        name: String,
        entryNames: List<String>,
        entryArgExprs: List<List<Expr>>,
        fields: List<TypeField>,
        token: Token,
    ): List<Expr.MapEntry> =
        entryNames.mapIndexed { ordinal, entryName ->
            val entryFields = mutableListOf<Expr.MapEntry>()
            entryFields +=
                Expr.MapEntry(
                    "type",
                    null,
                    Expr.Literal(RotValue.StringValue(name), token.span),
                    token.span,
                )
            entryFields +=
                Expr.MapEntry(
                    "name",
                    null,
                    Expr.Literal(RotValue.StringValue(entryName), token.span),
                    token.span,
                )
            entryFields +=
                Expr.MapEntry(
                    "ordinal",
                    null,
                    Expr.Literal(RotValue.IntValue(ordinal.toLong()), token.span),
                    token.span,
                )
            fields.forEachIndexed { index, field ->
                entryFields +=
                    Expr.MapEntry(
                        field.name,
                        null,
                        entryArgExprs[ordinal].getOrNull(index)
                            ?: field.defaultValue
                            ?: Expr.Literal(RotValue.NullValue, token.span),
                        token.span,
                    )
            }
            Expr.MapEntry(
                entryName,
                null,
                Expr.MapLiteral(entryFields, token.span),
                token.span,
            )
        }

    /** Literal value of an expression when it is a plain literal (enum patterns). */
    private fun literalValue(expr: Expr?): RotValue? =
        when (expr) {
            is Expr.Literal -> expr.value
            is Expr.Unary ->
                if (expr.op == UnaryOp.NEG) {
                    when (val inner = literalValue(expr.operand)) {
                        is RotValue.IntValue -> RotValue.IntValue(-inner.value)
                        is RotValue.FloatValue -> RotValue.FloatValue(-inner.value)
                        else -> null
                    }
                } else {
                    null
                }
            else -> null
        }

    /**
     * `object Audio { var volume: Float = 0.8; fun play() { ... } }`
     * A singleton tagged map plus generated methods; `Audio.play()` and
     * `Audio.volume = 0.5` work as expected.
     */
    private fun parseObject(
        functions: MutableList<FunctionDecl>,
        body: MutableList<Stmt>,
        exported: Boolean,
        sealedParent: String?,
    ) {
        val token = advance() // object
        val name = expect(TokenKind.IDENT, "an object name").lexeme
        val supertype = parseSupertype() ?: sealedParent
        declaredTypeNames += name
        objectNames += name
        val properties = mutableListOf<TypeField>()
        val methods = mutableListOf<FunctionDecl>()
        val companionMethods = mutableListOf<FunctionDecl>()
        if (check(TokenKind.LBRACE)) {
            parseClassBody(
                name,
                isObjectBody = true,
                constructorFields = emptyList(),
                bodyFields = properties,
                methods = methods,
                companionMethods = companionMethods,
                functions = functions,
            )
        }
        val decl =
            TypeDecl(
                name = name,
                kind = TypeDeclKind.OBJECT,
                fields = properties,
                supertype = supertype,
                span = token.span,
                methods = methods,
                companionMethods = companionMethods,
            )
        typeDecls += decl
        val entries = mutableListOf<Expr.MapEntry>()
        entries +=
            Expr.MapEntry(
                "type",
                null,
                Expr.Literal(
                    RotValue.StringValue(if (sealedParent != null) name else "object:$name"),
                    token.span,
                ),
                token.span,
            )
        if (supertype != null) {
            entries +=
                Expr.MapEntry(
                    "\$super",
                    null,
                    Expr.Literal(RotValue.StringValue(supertype), token.span),
                    token.span,
                )
        }
        for (property in properties) {
            entries +=
                Expr.MapEntry(
                    property.name,
                    null,
                    property.defaultValue ?: Expr.Literal(RotValue.NullValue, property.span),
                    property.span,
                )
        }
        body +=
            Stmt.Declare(
                name,
                true,
                RotType.MAP,
                Expr.MapLiteral(entries, token.span),
                token.span,
                // The singleton is typed as its own declared type, not as
                // a bare Map: `Audio.volume` resolves against the object
                // fields and `Audio.nope` is a compile-time error.
                richType = TypeExpr.Named(name),
                exported = exported,
            )
    }

    /**
     * Rotlang's own gameplay declaration (not Kotlin): a scene with
     * enter/tick/draw sections, dispatched by the generated
     * `sceneEnter(name)` / `sceneTick(name, dt)` / `sceneDraw(name)`.
     * ```
     * scene menu {
     *     enter { playMusic("menu", 0.5) }
     *     tick { if (keyPressed("space")) { startGame() } }
     *     draw { drawText(40.0, 60.0, "MENU", 32.0, "#ffffff", 10) }
     * }
     * ```
     * The tick section receives `dt: Float` unless it declares parameters.
     */
    private fun parseScene(functions: MutableList<FunctionDecl>) {
        val token = advance() // scene
        val name = expect(TokenKind.IDENT, "a scene name").lexeme
        expect(TokenKind.LBRACE, "'{' to start scene sections")
        val sections = mutableListOf<String>()
        val sectionDecls = mutableListOf<FunctionDecl>()
        while (!check(TokenKind.RBRACE)) {
            if (check(TokenKind.EOF)) fail("Expected '}' to close scene declaration")
            skipSemicolons()
            if (check(TokenKind.RBRACE)) break
            val section = expect(TokenKind.IDENT, "a scene section name (enter, tick, draw, ...)")
            val parameters =
                if (check(TokenKind.LPAREN)) {
                    parseParameters()
                } else if (section.lexeme == "tick") {
                    listOf(
                        Parameter(
                            "dt",
                            RotType.FLOAT,
                            section.span,
                            richType = TypeExpr.FLOAT,
                        ),
                    )
                } else {
                    emptyList()
                }
            val sectionBody = parseBlock()
            sections += section.lexeme
            val decl =
                FunctionDecl(
                    name = section.lexeme,
                    parameters = parameters,
                    returnTypeAnnotation = null,
                    body = sectionBody,
                    span = section.span,
                )
            sectionDecls += decl
            functions += decl.copy(name = "__rot_scene_${name}_${section.lexeme}")
        }
        advance() // }
        sceneSections[name] = sections
        typeDecls +=
            TypeDecl(
                name = name,
                kind = TypeDeclKind.SCENE,
                variants = sections,
                span = token.span,
                methods = sectionDecls,
            )
    }

    /**
     * Rotlang's own gameplay declaration: an entity archetype table entry.
     * ```
     * archetype bat { hp = 30.0; sprite = "bat"; speed = 95.0; score = 10 }
     * val tuning = archetype("bat")   // generated lookup, a Map
     * ```
     */
    private fun parseArchetype() {
        val token = advance() // archetype
        val name = expect(TokenKind.IDENT, "an archetype name").lexeme
        expect(TokenKind.LBRACE, "'{' to start archetype entries")
        val fields = mutableListOf<TypeField>()
        while (!check(TokenKind.RBRACE)) {
            if (check(TokenKind.EOF)) fail("Expected '}' to close archetype declaration")
            skipSemicolons()
            if (check(TokenKind.RBRACE)) break
            val field = expect(TokenKind.IDENT, "an archetype field name")
            expect(TokenKind.ASSIGN, "'=' after archetype field name")
            val value = parseExpression()
            fields +=
                TypeField(
                    field.lexeme,
                    false,
                    null,
                    field.span,
                    value,
                    constructorField = false,
                )
            match(TokenKind.COMMA)
            skipSemicolons()
        }
        advance() // }
        archetypeNames += name
        typeDecls +=
            TypeDecl(
                name = name,
                kind = TypeDeclKind.ARCHETYPE,
                fields = fields,
                span = token.span,
            )
    }

    /**
     * Property delegates, top-level: `val config by lazy { loadConfig() }`,
     * `var hp by observable(100) { old, new -> drawBar(...) }`. Reads and
     * writes of the name rewrite to generated getter/setter functions, so
     * call sites stay plain Kotlin-style property access.
     */
    private fun parseDelegate(
        name: Token,
        mutable: Boolean,
        topLevel: Boolean,
        token: Token,
    ): Stmt {
        advance() // by
        if (!topLevel) {
            fail("Delegates ('by lazy' / 'by observable') are top-level declarations in Rotlang", token)
        }
        val delegate = expect(TokenKind.IDENT, "a delegate name after 'by' (lazy, observable)")
        val backing = mutableListOf<Stmt>()
        when (delegate.lexeme) {
            "lazy" -> {
                if (mutable) fail("'by lazy' needs 'val', not 'var'", delegate)
                val initializer =
                    if (check(TokenKind.LBRACE)) {
                        parseBraceLambda()
                    } else if (match(TokenKind.LPAREN)) {
                        val lambda =
                            if (check(TokenKind.LBRACE)) parseBraceLambda() else parseExpression()
                        expect(TokenKind.RPAREN, "')' after lazy initializer")
                        lambda
                    } else {
                        fail("Expected '{ ... }' after 'by lazy'", delegate)
                    }
                delegates[name.lexeme] = "lazy"
                backing +=
                    Stmt.Declare(
                        "__rot_${name.lexeme}_delegate",
                        true,
                        RotType.MAP,
                        Expr.MapLiteral(
                            listOf(
                                Expr.MapEntry(
                                    "computed",
                                    null,
                                    Expr.Literal(RotValue.BoolValue(false), token.span),
                                    token.span,
                                ),
                                Expr.MapEntry(
                                    "value",
                                    null,
                                    Expr.Literal(RotValue.NullValue, token.span),
                                    token.span,
                                ),
                                Expr.MapEntry("init", null, initializer, token.span),
                            ),
                            token.span,
                        ),
                        token.span,
                    )
            }
            "observable" -> {
                if (!mutable) fail("'by observable' needs 'var', not 'val'", delegate)
                expect(TokenKind.LPAREN, "'(' with the initial value after 'by observable'")
                val initial = parseExpression()
                expect(TokenKind.RPAREN, "')' after observable initial value")
                if (!check(TokenKind.LBRACE)) {
                    fail("Expected '{ old, new -> ... }' after 'by observable(...)'", delegate)
                }
                val callback = parseBraceLambda()
                delegates[name.lexeme] = "observable"
                backing +=
                    Stmt.Declare(
                        "__rot_${name.lexeme}_value",
                        true,
                        null,
                        initial,
                        token.span,
                    )
                backing +=
                    Stmt.Declare(
                        "__rot_${name.lexeme}_onChange",
                        false,
                        null,
                        callback,
                        token.span,
                    )
            }
            else ->
                fail(
                    "Unknown delegate '${delegate.lexeme}' (supported: lazy, observable)",
                    delegate,
                )
        }
        return Stmt.Block(backing, token.span, transparent = true)
    }

    /** Sealed variants are finalized once every declaration was seen. */
    private fun finalizedTypeDecls(): List<TypeDecl> =
        typeDecls.map { decl ->
            if (decl.kind == TypeDeclKind.SEALED_CLASS ||
                decl.kind == TypeDeclKind.SEALED_INTERFACE
            ) {
                decl.copy(
                    variants =
                        typeDecls
                            .filter { it.supertype == decl.name }
                            .map { it.name },
                )
            } else {
                decl
            }
        }

    /**
     * Generated functions/globals backing the sugar: scene dispatch, the
     * archetype table, data-class copy/toString/component dispatch, enum
     * values/valueOf, operator dispatch and delegate accessors. Generated
     * as Rotlang source and parsed by a sub-parser, so the sugar is defined
     * in Rotlang itself and checked by the same checker.
     */
    private fun generatedDeclarations(
        @Suppress("UNUSED_PARAMETER") userFunctions: List<FunctionDecl>,
    ): Pair<List<FunctionDecl>, List<Stmt>> {
        val source = StringBuilder()
        appendSceneGenerated(source)
        appendArchetypeGenerated(source)
        appendDataGenerated(source)
        appendEnumGenerated(source)
        appendOperatorGenerated(source)
        appendDelegateGenerated(source)
        if (source.isEmpty() && generatedGlobals.isEmpty()) {
            return emptyList<FunctionDecl>() to emptyList()
        }
        val lexed = Lexer(source.toString()).tokenize()
        check(lexed.errors.isEmpty()) { "generated Rotlang failed to lex: ${lexed.errors}" }
        val parsed = Parser(lexed.tokens).parseProgram()
        val program =
            (parsed as? ParseResult.Ok)?.program
                ?: error("generated Rotlang failed to parse: ${(parsed as ParseResult.Failed).error}")
        return program.functions to (program.body + generatedGlobals)
    }

    private fun appendSceneGenerated(source: StringBuilder) {
        if (sceneSections.isEmpty()) return
        source.append("val __rot_sceneTable = {\n")
        for ((scene, sections) in sceneSections) {
            source.append("    $scene: {")
            source.append(sections.joinToString(", ") { "$it: __rot_scene_${scene}_$it" })
            source.append("},\n")
        }
        source.append("}\n")
        source.append(
            """
            fun sceneHas(name: String): Bool = hasKey(__rot_sceneTable, name)
            fun sceneNames(): List = keys(__rot_sceneTable)
            fun sceneEnter(name: String) {
                if (hasKey(__rot_sceneTable, name)) {
                    val scene: Any = __rot_sceneTable[name]
                    if (hasKey(scene, "enter")) { scene.enter() }
                }
            }
            fun sceneTick(name: String, dt: Float) {
                if (hasKey(__rot_sceneTable, name)) {
                    val scene: Any = __rot_sceneTable[name]
                    if (hasKey(scene, "tick")) { scene.tick(dt) }
                }
            }
            fun sceneDraw(name: String) {
                if (hasKey(__rot_sceneTable, name)) {
                    val scene: Any = __rot_sceneTable[name]
                    if (hasKey(scene, "draw")) { scene.draw() }
                }
            }

            """.trimIndent(),
        )
    }

    private fun appendArchetypeGenerated(source: StringBuilder) {
        if (archetypeNames.isEmpty()) return
        source.append("val __rot_archetypes = {\n")
        for (decl in typeDecls.filter { it.kind == TypeDeclKind.ARCHETYPE }) {
            source.append("    ${decl.name}: {")
            source.append(
                decl.fields.joinToString(", ") { field ->
                    "${field.name}: ${AstFormatter.formatExpression(field.defaultValue!!)}"
                },
            )
            source.append("},\n")
        }
        source.append("}\n")
        source.append(
            """
            fun archetype(name: String): Map {
                if (hasKey(__rot_archetypes, name)) { return __rot_archetypes[name] }
                return {}
            }
            fun archetypeNames(): List = keys(__rot_archetypes)
            fun hasArchetype(name: String): Bool = hasKey(__rot_archetypes, name)

            """.trimIndent(),
        )
    }

    private fun appendDataGenerated(source: StringBuilder) {
        val taggedTypes =
            typeDecls.filter {
                it.kind == TypeDeclKind.DATA_CLASS ||
                    it.kind == TypeDeclKind.ENUM_CLASS ||
                    it.kind == TypeDeclKind.OBJECT
            }
        if (taggedTypes.isEmpty() && maxComponent == 0) return
        // copy: one dispatcher, parameters are the union of data fields.
        if (dataTypes.isNotEmpty()) {
            val unionFields =
                dataTypes.values
                    .flatMap { it.fields.filter { field -> field.constructorField } }
                    .map { it.name }
                    .distinct()
            source.append("fun __rot_copy(selfValue: Any")
            for (field in unionFields) source.append(", $field: Any = null")
            source.append("): Any {\n")
            source.append("    val tag = getOr(selfValue, \"type\", \"\")\n")
            source.append("    return when (tag) {\n")
            for ((typeName, decl) in dataTypes) {
                val constructorFields = decl.fields.filter { it.constructorField }
                source.append("        \"$typeName\" -> $typeName(")
                source.append(
                    constructorFields.joinToString(", ") { field ->
                        "${field.name} = ${field.name} ?: getOr(selfValue, \"${field.name}\", null)"
                    },
                )
                source.append(")\n")
            }
            source.append("        else -> selfValue\n    }\n}\n")
        }
        // toString: Kotlin data-class shape `Player(name=Ada, hp=30)`.
        source.append("fun __rot_toString(value: Any): String {\n")
        source.append("    if (!(value is Map)) { return str(value) }\n")
        source.append("    val tag = getOr(value, \"type\", \"\")\n")
        source.append("    return when (tag) {\n")
        for (decl in taggedTypes) {
            val shownFields =
                when (decl.kind) {
                    TypeDeclKind.ENUM_CLASS ->
                        listOf("name", "ordinal") +
                            decl.fields.map { it.name }
                    else -> decl.fields.map { it.name }
                }
            val label =
                if (decl.kind == TypeDeclKind.OBJECT) decl.name else decl.name
            source.append("        \"${decl.name}\" -> \"$label(")
            source.append(
                shownFields.joinToString(", ") { field ->
                    "$field=\${getOr(value, \"$field\", null)}"
                },
            )
            source.append(")\"\n")
            if (decl.kind == TypeDeclKind.OBJECT) {
                source.append("        \"object:${decl.name}\" -> \"$label(")
                source.append(
                    shownFields.joinToString(", ") { field ->
                        "$field=\${getOr(value, \"$field\", null)}"
                    },
                )
                source.append(")\"\n")
            }
        }
        source.append("        else -> str(value)\n    }\n}\n")
        // componentN for positional destructuring.
        val componentCount =
            maxOf(
                maxComponent,
                dataTypes.values.maxOfOrNull { it.fields.count { f -> f.constructorField } } ?: 0,
            )
        for (index in 1..componentCount) {
            source.append("fun __rot_component$index(value: Any): Any {\n")
            source.append("    if (value is List) { return value[${index - 1}] }\n")
            source.append("    val tag = getOr(value, \"type\", \"\")\n")
            source.append("    return when (tag) {\n")
            for ((typeName, decl) in dataTypes) {
                val field =
                    decl.fields.filter { it.constructorField }.getOrNull(index - 1)
                        ?: continue
                source.append(
                    "        \"$typeName\" -> getOr(value, \"${field.name}\", null)\n",
                )
            }
            source.append("        else -> null\n    }\n}\n")
        }
        // Method dispatchers, one per method name across tagged types.
        val methodsByName = mutableMapOf<String, MutableList<Pair<String, FunctionDecl>>>()
        for (decl in taggedTypes) {
            for (method in decl.methods) {
                methodsByName.getOrPut(method.name) { mutableListOf() } += decl.name to method
            }
        }
        for ((methodName, definitions) in methodsByName) {
            val arity =
                definitions
                    .first()
                    .second.parameters.size
            val params = (0 until arity).map { "arg$it" }
            source.append("fun __rot_dispatch_$methodName(value: Any")
            for (param in params) source.append(", $param: Any = null")
            source.append("): Any {\n")
            source.append("    val tag = getOr(value, \"type\", \"\")\n")
            source.append("    return when (tag) {\n")
            for ((typeName, _) in definitions) {
                val args = (listOf("value") + params).joinToString(", ")
                source.append("        \"$typeName\" -> __rot_method_${typeName}_$methodName($args)\n")
                val decl = taggedTypes.first { it.name == typeName }
                if (decl.kind == TypeDeclKind.OBJECT) {
                    source.append(
                        "        \"object:$typeName\" -> __rot_method_${typeName}_$methodName($args)\n",
                    )
                }
            }
            source.append(
                "        else -> throw \"No method '$methodName' on type '\" + str(tag) + \"'\"\n",
            )
            source.append("    }\n}\n")
        }
    }

    private fun appendEnumGenerated(source: StringBuilder) {
        for (decl in typeDecls.filter { it.kind == TypeDeclKind.ENUM_CLASS }) {
            source.append(
                "fun __rot_enum_values_${decl.name}(): List = " +
                    "[${decl.enumEntries.joinToString(", ") { "${decl.name}.$it" }}]\n",
            )
            source.append(
                """
                fun __rot_enum_valueOf_${decl.name}(entryName: String): Any {
                    val found = getOr(${decl.name}, entryName, null)
                    if (found == null) { throw "No enum entry '${decl.name}.' + entryName" }
                    return found
                }

                """.trimIndent(),
            )
        }
    }

    private fun appendOperatorGenerated(source: StringBuilder) {
        val binaryOps =
            mapOf(
                "plus" to "+",
                "minus" to "-",
                "times" to "*",
                "div" to "/",
                "rem" to "%",
            )
        for ((opName, symbol) in binaryOps) {
            val receivers = operatorReceivers[opName] ?: continue
            source.append("fun __rot_op_$opName(a: Any, b: Any): Any {\n")
            source.append("    if (a is Map) {\n")
            val typed = receivers.filter { it.isNotEmpty() }
            if (typed.isEmpty()) {
                source.append("        return $opName(a, b)\n")
            } else {
                source.append("        val tag = getOr(a, \"type\", \"\")\n")
                source.append("        when (tag) {\n")
                for (receiver in typed.distinct()) {
                    source.append("            \"$receiver\" -> return $opName(a, b)\n")
                }
                source.append("            else -> {}\n        }\n")
            }
            source.append("    }\n    return a $symbol b\n}\n")
        }
        if (operatorReceivers.containsKey("unaryMinus")) {
            val receivers = operatorReceivers.getValue("unaryMinus").filter { it.isNotEmpty() }
            source.append("fun __rot_op_unaryMinus(a: Any): Any {\n")
            source.append("    if (a is Map) {\n")
            if (receivers.isEmpty()) {
                source.append("        return unaryMinus(a)\n")
            } else {
                source.append("        val tag = getOr(a, \"type\", \"\")\n")
                source.append("        when (tag) {\n")
                for (receiver in receivers.distinct()) {
                    source.append("            \"$receiver\" -> return unaryMinus(a)\n")
                }
                source.append("            else -> {}\n        }\n")
            }
            source.append("    }\n    return -a\n}\n")
        }
        if (operatorReceivers.containsKey("compareTo")) {
            val receivers = operatorReceivers.getValue("compareTo").filter { it.isNotEmpty() }
            source.append("fun __rot_op_compare(a: Any, b: Any): Int {\n")
            source.append("    if (a is Map) {\n")
            if (receivers.isEmpty()) {
                source.append("        return compareTo(a, b)\n")
            } else {
                source.append("        val tag = getOr(a, \"type\", \"\")\n")
                source.append("        when (tag) {\n")
                for (receiver in receivers.distinct()) {
                    source.append("            \"$receiver\" -> return compareTo(a, b)\n")
                }
                source.append("            else -> {}\n        }\n")
            }
            source.append("    }\n")
            source.append("    if (a < b) { return -1 }\n")
            source.append("    if (a > b) { return 1 }\n")
            source.append("    return 0\n}\n")
        }
    }

    private fun appendDelegateGenerated(source: StringBuilder) {
        for ((name, kind) in delegates) {
            when (kind) {
                "lazy" ->
                    source.append(
                        """
                        fun __rot_get_$name(): Any {
                            var delegate = __rot_${name}_delegate
                            if (!delegate.computed) {
                                delegate.value = delegate.init()
                                delegate.computed = true
                                __rot_${name}_delegate = delegate
                            }
                            return delegate.value
                        }

                        """.trimIndent(),
                    )
                "observable" ->
                    source.append(
                        """
                        fun __rot_get_$name(): Any = __rot_${name}_value
                        fun __rot_set_$name(newValue: Any) {
                            val oldValue = __rot_${name}_value
                            __rot_${name}_value = newValue
                            __rot_${name}_onChange(oldValue, newValue)
                        }

                        """.trimIndent(),
                    )
            }
        }
    }

    /** Generated dispatch/glue functions the sugar rewrite must not touch. */
    private fun isGeneratedGlue(name: String): Boolean =
        name.startsWith("__rot_op_") ||
            name.startsWith("__rot_dispatch_") ||
            name.startsWith("__rot_component") ||
            name.startsWith("__rot_enum_") ||
            name in
            setOf(
                "__rot_copy",
                "__rot_toString",
                "sceneEnter",
                "sceneTick",
                "sceneDraw",
                "sceneHas",
                "sceneNames",
                "archetype",
                "archetypeNames",
                "hasArchetype",
            )

    /**
     * Post-parse rewrite for receiver-style calls and operators:
     * `x.doubled()` (extension), `player.copy(hp = 1)`, `player.toString()`,
     * `Kind.values()`, `Audio.play()`, `Player.create()` (companion),
     * delegate reads/writes, and `a + b` / `a < b` / `-a` when operator
     * functions are declared. Generated glue ([isGeneratedGlue]) is exempt;
     * user code inside generated scene/method functions is rewritten.
     */
    @Suppress("CyclomaticComplexMethod") // exhaustive syntax dispatch
    private fun rewriteProgram(program: Program): Program {
        val enumNames =
            typeDecls.filter { it.kind == TypeDeclKind.ENUM_CLASS }.map { it.name }.toSet()
        val binaryOperatorNames =
            mapOf(
                BinaryOp.ADD to "plus",
                BinaryOp.SUB to "minus",
                BinaryOp.MUL to "times",
                BinaryOp.DIV to "div",
                BinaryOp.MOD to "rem",
            )

        fun rewriteExpr(expr: Expr): Expr {
            when (expr) {
                is Expr.CallValue -> {
                    val callee = expr.callee
                    if (callee is Expr.Field) {
                        val target = callee.target
                        val name = callee.name
                        val targetName = (target as? Expr.Variable)?.name
                        return when {
                            name == "copy" && dataTypes.isNotEmpty() ->
                                Expr.Call(
                                    "__rot_copy",
                                    listOf(target) + expr.arguments,
                                    expr.span,
                                    listOf(null) + expr.argumentNames.ifEmpty { expr.arguments.map { null } },
                                )
                            name == "toString" &&
                                expr.arguments.isEmpty() &&
                                (
                                    dataTypes.isNotEmpty() ||
                                        enumNames.isNotEmpty() ||
                                        objectNames.isNotEmpty()
                                ) ->
                                Expr.Call("__rot_toString", listOf(target), expr.span)
                            name == "hashCode" && expr.arguments.isEmpty() ->
                                Expr.Call("hashCode", listOf(target), expr.span)
                            name == "equals" && expr.arguments.size == 1 ->
                                Expr.Binary(BinaryOp.EQ, target, expr.arguments[0], expr.span)
                            targetName != null &&
                                companionFunctions[targetName]?.contains(name) == true ->
                                Expr.Call(
                                    "__rot_companion_${targetName}_$name",
                                    expr.arguments,
                                    expr.span,
                                )
                            targetName != null && targetName in enumNames && name == "values" ->
                                Expr.Call("__rot_enum_values_$targetName", expr.arguments, expr.span)
                            targetName != null && targetName in enumNames && name == "valueOf" ->
                                Expr.Call("__rot_enum_valueOf_$targetName", expr.arguments, expr.span)
                            targetName != null &&
                                targetName in objectNames &&
                                name in methodNames ->
                                Expr.Call(
                                    "__rot_method_${targetName}_$name",
                                    listOf(target) + expr.arguments,
                                    expr.span,
                                )
                            name in extensionNames ->
                                Expr.Call(name, listOf(target) + expr.arguments, expr.span)
                            name in methodNames ->
                                Expr.Call(
                                    "__rot_dispatch_$name",
                                    listOf(target) + expr.arguments,
                                    expr.span,
                                )
                            else -> expr
                        }
                    }
                }
                is Expr.Field -> {
                    val targetName = (expr.target as? Expr.Variable)?.name
                    if (targetName != null && targetName in enumNames && expr.name == "entries") {
                        return Expr.Call("__rot_enum_values_$targetName", emptyList(), expr.span)
                    }
                }
                is Expr.Variable -> {
                    if (expr.name in delegates) {
                        return Expr.Call("__rot_get_${expr.name}", emptyList(), expr.span)
                    }
                }
                is Expr.Binary -> {
                    val opName = binaryOperatorNames[expr.op]
                    if (opName != null && operatorReceivers.containsKey(opName)) {
                        return Expr.Call(
                            "__rot_op_$opName",
                            listOf(expr.left, expr.right),
                            expr.span,
                        )
                    }
                    if (expr.op in setOf(BinaryOp.LT, BinaryOp.LE, BinaryOp.GT, BinaryOp.GE) &&
                        operatorReceivers.containsKey("compareTo")
                    ) {
                        return Expr.Binary(
                            expr.op,
                            Expr.Call(
                                "__rot_op_compare",
                                listOf(expr.left, expr.right),
                                expr.span,
                            ),
                            Expr.Literal(RotValue.IntValue(0), expr.span),
                            expr.span,
                        )
                    }
                }
                is Expr.Unary -> {
                    if (expr.op == UnaryOp.NEG && operatorReceivers.containsKey("unaryMinus")) {
                        return Expr.Call(
                            "__rot_op_unaryMinus",
                            listOf(expr.operand),
                            expr.span,
                        )
                    }
                }
                else -> Unit
            }
            return expr
        }

        fun rewriteStmt(statement: Stmt): Stmt =
            if (statement is Stmt.Assign && delegates[statement.name] == "observable") {
                Stmt.Expression(
                    Expr.Call(
                        "__rot_set_${statement.name}",
                        listOf(statement.value),
                        statement.span,
                    ),
                    statement.span,
                )
            } else {
                statement
            }

        return program.copy(
            functions =
                program.functions.map { function ->
                    // Scene sections, method bodies and delegate accessors
                    // are user code living inside __rot_ functions, so they
                    // are rewritten like any function. Pure glue is exempt:
                    // the operator dispatch fallback `a + b` must stay a
                    // native operation, not recurse into itself.
                    if (isGeneratedGlue(function.name)) {
                        function
                    } else {
                        val receiverFields =
                            function.receiverType
                                ?.let { dataTypes[it] }
                                ?.fields
                                ?.map { it.name }
                                ?.toSet()
                                ?: emptySet()
                        val bound = function.parameters.map { it.name }.toMutableSet()
                        AstWalk.forEachStmt(Program(emptyList(), function.body)) { statement ->
                            when (statement) {
                                is Stmt.Declare -> bound += statement.name
                                is Stmt.For -> bound += statement.name
                                else -> Unit
                            }
                        }
                        function.copy(
                            body =
                                AstWalk.transformStatements(
                                    function.body,
                                    exprHook = { expr ->
                                        val rewritten = rewriteExpr(expr)
                                        if (rewritten is Expr.Variable &&
                                            rewritten.name in receiverFields &&
                                            rewritten.name !in bound
                                        ) {
                                            Expr.Field(
                                                Expr.Variable("this", rewritten.span),
                                                rewritten.name,
                                                rewritten.span,
                                            )
                                        } else {
                                            rewritten
                                        }
                                    },
                                    stmtHook = ::rewriteStmt,
                                ),
                        )
                    }
                },
            body =
                AstWalk.transformStatements(
                    program.body,
                    exprHook = ::rewriteExpr,
                    stmtHook = ::rewriteStmt,
                ),
        )
    }

    private companion object {
        val KNOWN_TYPES: Set<String> =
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
    }
}
