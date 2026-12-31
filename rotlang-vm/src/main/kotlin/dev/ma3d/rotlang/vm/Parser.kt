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
 * Grammar sketch (semicolons optional, newlines insignificant except after
 * `return`/`throw`/`yield`/`break`/`continue`):
 * ```
 * program    := (import | export? fnDecl | statement)*
 * import     := "import" STRING ("as" IDENT)?
 *             | "import" "{" IDENT ("," IDENT)* "}" "from" STRING
 * fnDecl     := "fn" IDENT ("<" IDENT ("," IDENT)* ">")? "(" params? ")"
 *               ("->" type | ":" type)? block
 * params     := param ("," param)*        // param := IDENT (":" type)? ("=" expr)?
 * statement  := ("let"|"val"|"var") (IDENT | "[" names "]" | "{" names "}")
 *                 (":" type)? "=" expr
 *             | IDENT ("="|"+="|"-="|"*="|"/="|"%="|"++"|"--") expr?
 *             | IDENT "[" expr "]" ("="|"+="|...) expr
 *             | IDENT "." IDENT ("="|"+="|...) expr
 *             | "if" cond block ("else" (block | ifStatement))?
 *             | "while" cond block | "do" block "while" cond
 *             | "for" "("? IDENT "in" expr ")"? block
 *             | "try" block "catch" ("(" IDENT ")")? block
 *             | "throw" expr | "yield" expr
 *             | "match" expr "{" branches "}"
 *             | "return" expr? | "break" | "continue" | block | expr
 * type       := postfixType ("|" postfixType)*
 * postfixType:= primaryType "?"*
 * primaryType:= IDENT ("<" type ("," type)* ">")?
 *             | "(" (type ("," type)*)? ")" "->" type
 * expr       := pipe (".." | "..<") pipe)?          // range, lowest
 * pipe       := ternary ("|>" (IDENT ("(" args ")")? | lambda))*
 * ternary    := elvis ("?" expr ":" expr)?
 * elvis      := orExpr ("?:" orExpr)*
 * orExpr     := andExpr ("||" andExpr)*
 * andExpr    := bitOr ("&&" bitOr)*
 * bitOr      := bitXor ("|" bitXor)*
 * bitXor     := bitAnd ("^" bitAnd)*
 * bitAnd     := equality ("&" equality)*
 * equality   := comparison (("=="|"!=") comparison)*
 * comparison := shift (("<"|"<="|">"|">="|"in"|"is" type) shift?)*
 * shift      := additive (("<<"|">>") additive)*
 * additive   := multiplicative (("+"|"-") multiplicative)*
 * multiplicative := power (("*"|"/"|"%") power)*
 * power      := unary ("**" power)?                  // right associative
 * unary      := ("-"|"!"|"not"|"~"|"++"|"--") unary | postfix
 * postfix    := primary ( "(" args? ")" | "[" expr "]" | "." IDENT
 *                       | "?." IDENT | "?.[" expr "]" )*
 * primary    := literal | "null" | IDENT | "(" expr ")" | "[" elements? "]"
 *             | "{" mapEntries? "}" | lambda | matchExpr
 * lambda     := "fn" "(" params? ")" ("->" type)? ("=>" expr | block)
 * matchExpr  := "match" expr "{" (pattern ("if" expr)? "->" (expr | block) ","?)* "}"
 * pattern    := literal ("|" literal)* | INT ".." INT | "_" | IDENT ("is" type)?
 *             | "is" type
 * ```
 * Calls are by name (`name(args)`, named arguments `name(x = 1)`) or by value
 * for arbitrary function-valued expressions. Index/field assignment targets a
 * plain variable; nested containers are updated by reassignment.
 */
public class Parser(
    private val tokens: List<Token>,
) {
    private var pos: Int = 0
    private var pendingGreater: Int = 0
    private var syntheticCounter: Int = 0

    private class ParseFailure(
        val error: ScriptError,
    ) : RuntimeException(error.message)

    public fun parseProgram(): ParseResult =
        try {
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
                        when {
                            check(TokenKind.FN) -> functions += parseFunction(exported = true)
                            check(TokenKind.LET) || check(TokenKind.VAR) -> {
                                val declared = parseDeclare(exported = true)
                                if (declared is Stmt.Block && declared.transparent) {
                                    body += declared.body
                                } else {
                                    body += declared
                                }
                            }
                            else -> fail("Expected 'fn', 'let' or 'var' after 'export'")
                        }
                    }
                    check(TokenKind.FN) -> functions += parseFunction(exported = false)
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
            ParseResult.Ok(Program(functions, body, imports))
        } catch (failure: ParseFailure) {
            ParseResult.Failed(failure.error)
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

    private fun parsePrimaryType(): TypeExpr {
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
                args += parseType()
                when {
                    match(TokenKind.COMMA) -> Unit
                    consumeGreater() -> return TypeExpr.Generic(name, args)
                    else -> fail("Expected ',' or '>' in generic type arguments")
                }
            }
        }
        val known = name in KNOWN_TYPES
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

    private fun parseFunction(exported: Boolean): FunctionDecl {
        val fnToken = advance() // fn
        val name = expect(TokenKind.IDENT, "a function name after 'fn'")
        val typeParameters = mutableListOf<String>()
        if (check(TokenKind.LT)) {
            advance()
            while (true) {
                typeParameters += expect(TokenKind.IDENT, "a type parameter name").lexeme
                when {
                    match(TokenKind.COMMA) -> Unit
                    consumeGreater() -> break
                    else -> fail("Expected ',' or '>' in type parameters")
                }
            }
        }
        val parameters = parseParameters()
        val richReturn =
            when {
                match(TokenKind.ARROW) -> parseType()
                match(TokenKind.COLON) -> parseType()
                else -> null
            }
        val body = parseBlock()
        return FunctionDecl(
            name.lexeme,
            parameters,
            richReturn?.erased(),
            body,
            fnToken.span,
            typeParameters = typeParameters,
            richReturnType = richReturn,
            exported = exported,
        )
    }

    private fun parseBlock(): List<Stmt> {
        expect(TokenKind.LBRACE, "'{' to start a block")
        val statements = mutableListOf<Stmt>()
        while (!check(TokenKind.RBRACE)) {
            if (check(TokenKind.EOF)) fail("Expected '}' to close the block but found end of input")
            skipSemicolons()
            if (check(TokenKind.RBRACE)) break
            if (check(TokenKind.FN) && peekAt(1).kind == TokenKind.IDENT) {
                fail("Nested named 'fn' declarations are not supported; use a lambda: let f = fn(x) => x")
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

    private fun parseCondition(): Expr =
        if (check(TokenKind.LPAREN)) {
            // Ambiguous: `(a + b) { }` vs condition in parens. A parenthesised
            // condition is only taken when a block follows the closing paren;
            // otherwise the parens belong to the expression. We parse the
            // expression either way, so simply parse an expression: postfix
            // parsing stops before '{' because '{' is not an operator. The one
            // hazard is `if (x) { }` where parseExpression consumes `(x)` and
            // then sees '{' — which is exactly the block. So plain expression
            // parsing is correct for both shapes.
            parseExpression()
        } else {
            parseExpression()
        }

    private fun parseDeclare(exported: Boolean = false): Stmt {
        val token = advance() // let/var
        val mutable = token.kind == TokenKind.VAR
        return when {
            check(TokenKind.LBRACKET) -> {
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
                Stmt.Block(statements, token.span, transparent = true)
            }
            check(TokenKind.LBRACE) -> {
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
                Stmt.Block(statements, token.span, transparent = true)
            }
            else -> {
                val name = expect(TokenKind.IDENT, "a variable name after '${token.lexeme}'")
                val rich = if (match(TokenKind.COLON)) parseType() else null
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
            TokenKind.LBRACE -> Stmt.Block(parseBlock(), token.span)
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
            val iterable = parseExpression()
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
        val iterable = parseExpression()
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
        val token = advance() // match
        val subject = parseExpression()
        val branches = parseMatchBranches(statementForm = true)
        return Stmt.Match(subject, branches, token.span)
    }

    private fun parseMatchExpression(): Expr {
        val token = advance() // match
        val subject = parseExpression()
        val branches = parseMatchBranches(statementForm = false)
        return Expr.Match(subject, branches, token.span)
    }

    private fun parseMatchBranches(statementForm: Boolean): List<Expr.MatchBranch> {
        expect(TokenKind.LBRACE, "'{' to start match branches")
        val branches = mutableListOf<Expr.MatchBranch>()
        while (!check(TokenKind.RBRACE)) {
            if (check(TokenKind.EOF)) fail("Expected '}' to close match but found end of input")
            skipSemicolons()
            if (check(TokenKind.RBRACE)) break
            val branchToken = current()
            val pattern = parsePattern()
            val guard =
                if (check(TokenKind.IF)) {
                    advance()
                    parseExpression()
                } else {
                    null
                }
            expect(TokenKind.ARROW, "'->' after match pattern")
            if (check(TokenKind.LBRACE)) {
                val body = parseBlock()
                branches += Expr.MatchBranch(pattern, guard, body, null, branchToken.span)
            } else {
                val value = parseExpression()
                branches +=
                    if (statementForm) {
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
            match(TokenKind.COMMA)
            skipSemicolons()
        }
        advance() // }
        if (branches.isEmpty()) fail("match needs at least one branch")
        return branches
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
            TokenKind.INT_LITERAL, TokenKind.FLOAT_LITERAL, TokenKind.STRING_LITERAL -> {
                advance()
                val value = token.literal ?: RotValue.UnitValue
                if (value is RotValue.IntValue &&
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
            TokenKind.MINUS -> {
                advance()
                val number = current()
                if (number.kind == TokenKind.INT_LITERAL) {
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

    // -- expressions ----------------------------------------------------------

    private fun parseExpression(): Expr {
        val left = parsePipe()
        return when {
            check(TokenKind.DOT_DOT) -> {
                val op = advance()
                Expr.Range(left, parsePipe(), inclusive = true, span = op.span)
            }
            check(TokenKind.DOT_DOT_LT) -> {
                val op = advance()
                Expr.Range(left, parsePipe(), inclusive = false, span = op.span)
            }
            else -> left
        }
    }

    private fun parsePipe(): Expr {
        var left = parseTernary()
        while (check(TokenKind.PIPE_GT)) {
            val op = advance()
            left =
                when {
                    check(TokenKind.FN) -> {
                        val lambda = parseLambda()
                        Expr.CallValue(lambda, listOf(left), op.span)
                    }
                    check(TokenKind.IDENT) -> {
                        val name = advance()
                        if (check(TokenKind.LPAREN)) {
                            val (args, names) = parseCallArguments()
                            Expr.Call(name.lexeme, listOf(left) + args, name.span, listOf(null) + names)
                        } else {
                            Expr.Call(name.lexeme, listOf(left), name.span)
                        }
                    }
                    else -> fail("Expected a function name or lambda after '|>'")
                }
        }
        return left
    }

    private fun parseTernary(): Expr {
        val condition = parseElvis()
        if (!check(TokenKind.QUESTION)) return condition
        val op = advance()
        val thenExpr = parseExpression()
        expect(TokenKind.COLON, "':' in ternary expression")
        val elseExpr = parseExpression()
        return Expr.Ternary(condition, thenExpr, elseExpr, op.span)
    }

    private fun parseElvis(): Expr {
        var left = parseOr()
        while (check(TokenKind.ELVIS)) {
            val op = advance()
            left = Expr.Elvis(left, parseOr(), op.span)
        }
        return left
    }

    private fun parseOr(): Expr {
        var left = parseAnd()
        while (check(TokenKind.OR_OR)) {
            val op = advance()
            left = Expr.Binary(BinaryOp.OR, left, parseAnd(), op.span)
        }
        return left
    }

    private fun parseAnd(): Expr {
        var left = parseBitOr()
        while (check(TokenKind.AND_AND)) {
            val op = advance()
            left = Expr.Binary(BinaryOp.AND, left, parseBitOr(), op.span)
        }
        return left
    }

    private fun parseBitOr(): Expr {
        var left = parseBitXor()
        while (check(TokenKind.PIPE)) {
            val op = advance()
            left = Expr.Binary(BinaryOp.BIT_OR, left, parseBitXor(), op.span)
        }
        return left
    }

    private fun parseBitXor(): Expr {
        var left = parseBitAnd()
        while (check(TokenKind.CARET)) {
            val op = advance()
            left = Expr.Binary(BinaryOp.BIT_XOR, left, parseBitAnd(), op.span)
        }
        return left
    }

    private fun parseBitAnd(): Expr {
        var left = parseEquality()
        while (check(TokenKind.AMP)) {
            val op = advance()
            left = Expr.Binary(BinaryOp.BIT_AND, left, parseEquality(), op.span)
        }
        return left
    }

    private fun parseEquality(): Expr {
        var left = parseComparison()
        while (check(TokenKind.EQ_EQ) || check(TokenKind.NOT_EQ)) {
            val op = advance()
            val kind = if (op.kind == TokenKind.EQ_EQ) BinaryOp.EQ else BinaryOp.NE
            left = Expr.Binary(kind, left, parseComparison(), op.span)
        }
        return left
    }

    private fun parseComparison(): Expr {
        var left = parseShift()
        while (true) {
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
                        Expr.Binary(BinaryOp.IN, left, parseShift(), op.span)
                    }
                    TokenKind.IS -> {
                        val op = advance()
                        Expr.IsType(left, parseType(), op.span)
                    }
                    else -> return left
                }
        }
    }

    private fun parseShift(): Expr {
        var left = parseAdditive()
        while (check(TokenKind.SHL) || check(TokenKind.SHR)) {
            val op = advance()
            val kind = if (op.kind == TokenKind.SHL) BinaryOp.SHL else BinaryOp.SHR
            left = Expr.Binary(kind, left, parseAdditive(), op.span)
        }
        return left
    }

    private fun parseAdditive(): Expr {
        var left = parseMultiplicative()
        while (check(TokenKind.PLUS) || check(TokenKind.MINUS)) {
            val op = advance()
            val kind = if (op.kind == TokenKind.PLUS) BinaryOp.ADD else BinaryOp.SUB
            left = Expr.Binary(kind, left, parseMultiplicative(), op.span)
        }
        return left
    }

    private fun parseMultiplicative(): Expr {
        var left = parsePower()
        while (check(TokenKind.STAR) || check(TokenKind.SLASH) || check(TokenKind.PERCENT)) {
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
        if (!check(TokenKind.STAR_STAR)) return base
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
                arguments += parseExpression()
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
                            if (names.any { it != null }) {
                                fail("Named arguments need a named function call", expr.span.let { current() })
                            }
                            Expr.CallValue(expr, arguments, expr.span)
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
                    else -> return expr
                }
        }
    }

    private fun parseLambda(): Expr.Lambda {
        val token = advance() // fn
        val parameters = parseParameters()
        val richReturn = if (match(TokenKind.ARROW)) parseType() else null
        val body =
            if (match(TokenKind.FAT_ARROW)) {
                listOf(Stmt.Return(parseExpression(), token.span))
            } else {
                parseBlock()
            }
        return Expr.Lambda(parameters, richReturn?.erased(), body, token.span, richReturn)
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
                advance()
                Expr.Variable(token.lexeme, token.span)
            }
            TokenKind.FN -> parseLambda()
            TokenKind.MATCH -> parseMatchExpression()
            TokenKind.LPAREN -> {
                advance()
                val inner = parseExpression()
                expect(TokenKind.RPAREN, "')' after expression")
                inner
            }
            TokenKind.LBRACKET -> parseListLiteral()
            TokenKind.LBRACE -> parseMapLiteral()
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
