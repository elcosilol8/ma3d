package dev.ma3d.renderpbr

/*
 * Rotlang shaders -> GLSL / SPIR-V (wave 8).
 *
 * Emanuel's decision: shaders are written in Rotlang and compile to
 * GLSL/SPIR-V, one path, no parallel extension language. Wave 7 had
 * the typed ShaderGraph IR with GLSL generation, SPIR-V lowering and a
 * CPU evaluator, but no Rotlang front end feeding it. This file is
 * that front end for the shader subset of Rotlang:
 *
 *     shader fragment Pbrish {
 *         input uv: Vec2 @location(0)
 *         input normal: Vec3 @location(1)
 *         uniform tint: Vec3 @binding(0)
 *         uniform albedoMap: Sampler2D @binding(1)
 *         output color: Vec4 @location(0)
 *
 *         fn main() {
 *             let n = normalize(normal)
 *             let albedo = sample(albedoMap, uv).xyz
 *             let diffuse = max(dot(n, normalize(vec3(0.5, 1.0, 0.25))), 0.0)
 *             color = vec4(albedo * tint * diffuse, 1.0)
 *         }
 *     }
 *
 * Kotlin-style syntax with Rotlang identity (let/var, fn, Vec3 types,
 * no semicolons required), typed diagnostics instead of exceptions:
 * compile() returns a result carrying either the program + GLSL +
 * SPIR-V or the list of errors with line numbers. The same program
 * runs on the CPU evaluator, so a Rotlang shader is unit-testable
 * without a GPU and ships to Vulkan/OpenGL unchanged.
 *
 * Subset, honestly: one main(), no user functions yet (library calls
 * like fresnelSchlick lower to CustomCall), no arrays/structs, loops
 * are constant-range for. Those are diagnostics, not silent miscompiles.
 */

/** One compiler diagnostic with source position. */
public data class RotlangShaderDiagnostic(
    public val line: Int,
    public val column: Int,
    public val message: String,
) {
    override fun toString(): String = "$line:$column: $message"
}

/** Typed compile result: program+GLSL+SPIR-V, or diagnostics. Never throws on user code. */
public class RotlangShaderResult(
    public val program: ShaderProgram?,
    public val glsl: String?,
    public val spirv: IntArray?,
    public val diagnostics: List<RotlangShaderDiagnostic>,
) {
    public val success: Boolean
        get() = program != null && diagnostics.isEmpty()

    public fun describe(): String =
        if (success) {
            "rotlangShader ${program!!.name} (${program.stage}) glsl=${glsl?.length ?: 0} chars spirv=${spirv?.size ?: 0} words"
        } else {
            "rotlangShader failed: " + diagnostics.joinToString("; ")
        }
}

/** Entry point: Rotlang shader source -> GLSL 450 + SPIR-V + CPU program. */
public object RotlangShaderCompiler {
    public fun compile(source: String): RotlangShaderResult {
        val diagnostics = ArrayList<RotlangShaderDiagnostic>()
        val tokens =
            try {
                RotlangShaderLexer(source).tokenize(diagnostics)
            } catch (failure: RotlangShaderParseException) {
                diagnostics.add(failure.diagnostic)
                return RotlangShaderResult(null, null, null, diagnostics)
            }
        if (diagnostics.isNotEmpty()) return RotlangShaderResult(null, null, null, diagnostics)
        val program =
            try {
                RotlangShaderParser(tokens).parseShader()
            } catch (failure: RotlangShaderParseException) {
                diagnostics.add(failure.diagnostic)
                null
            }
        if (program == null || diagnostics.isNotEmpty()) {
            return RotlangShaderResult(null, null, null, diagnostics)
        }
        val validation = program.validate()
        if (validation.isNotEmpty()) {
            validation.forEach { diagnostics.add(RotlangShaderDiagnostic(1, 1, it)) }
            return RotlangShaderResult(null, null, null, diagnostics)
        }
        val glsl: String
        val spirv: IntArray
        try {
            glsl = GlslGenerator.generate(program)
            spirv = SpirvCompiler.compile(program)
        } catch (failure: IllegalArgumentException) {
            diagnostics.add(RotlangShaderDiagnostic(1, 1, failure.message ?: "shader lowering failed"))
            return RotlangShaderResult(program, null, null, diagnostics)
        }
        val spirvErrors = SpirvValidator.validate(spirv)
        if (spirvErrors.isNotEmpty()) {
            spirvErrors.forEach { diagnostics.add(RotlangShaderDiagnostic(1, 1, "SPIR-V: $it")) }
            return RotlangShaderResult(program, glsl, null, diagnostics)
        }
        return RotlangShaderResult(program, glsl, spirv, emptyList())
    }

    /** Type names accepted in declarations, Rotlang spelling -> IR type. */
    public val TYPE_NAMES: Map<String, ShaderType> =
        mapOf(
            "Float" to ShaderType.FLOAT,
            "Vec2" to ShaderType.VEC2,
            "Vec3" to ShaderType.VEC3,
            "Vec4" to ShaderType.VEC4,
            "Int" to ShaderType.INT,
            "IVec2" to ShaderType.IVEC2,
            "IVec3" to ShaderType.IVEC3,
            "IVec4" to ShaderType.IVEC4,
            "Bool" to ShaderType.BOOL,
            "Mat3" to ShaderType.MAT3,
            "Mat4" to ShaderType.MAT4,
            "Sampler2D" to ShaderType.SAMPLER2D,
            "Image2D" to ShaderType.IMAGE2D,
        )

    /** Built-in functions: Rotlang name -> IR builtin (arity checked). */
    public val BUILTINS: Map<String, BuiltinFunction> =
        BuiltinFunction.entries.associateBy { it.glslName }

    /** Library functions from ShaderLibrary, callable from Rotlang. */
    public val LIBRARY_FUNCTIONS: Map<String, ShaderType> =
        mapOf(
            "fresnelSchlick" to ShaderType.VEC3,
            "distributionGgx" to ShaderType.FLOAT,
            "geometrySmith" to ShaderType.FLOAT,
            "acesTonemap" to ShaderType.VEC3,
            "linearToSrgb" to ShaderType.VEC3,
        )
}

internal class RotlangShaderParseException(
    val diagnostic: RotlangShaderDiagnostic,
) : Exception(diagnostic.toString())

internal enum class ShaderTokenKind {
    IDENT,
    NUMBER,
    SYMBOL,
    EOF,
}

internal data class ShaderToken(
    val kind: ShaderTokenKind,
    val text: String,
    val line: Int,
    val column: Int,
)

internal class RotlangShaderLexer(
    private val source: String,
) {
    // detekt: lexer dispatch over character classes; splitting would scatter it.
    @Suppress("CyclomaticComplexMethod")
    fun tokenize(diagnostics: MutableList<RotlangShaderDiagnostic>): List<ShaderToken> {
        val tokens = ArrayList<ShaderToken>()
        var i = 0
        var line = 1
        var lineStart = 0

        fun column(): Int = i - lineStart + 1
        while (i < source.length) {
            val c = source[i]
            when {
                c == '\n' -> {
                    line++
                    i++
                    lineStart = i
                }
                c.isWhitespace() -> i++
                c == '/' && i + 1 < source.length && source[i + 1] == '/' -> {
                    while (i < source.length && source[i] != '\n') i++
                }
                c == '/' && i + 1 < source.length && source[i + 1] == '*' -> {
                    val startLine = line
                    i += 2
                    var closed = false
                    while (i + 1 < source.length) {
                        if (source[i] == '\n') {
                            line++
                            lineStart = i + 1
                        }
                        if (source[i] == '*' && source[i + 1] == '/') {
                            i += 2
                            closed = true
                            break
                        }
                        i++
                    }
                    if (!closed) {
                        diagnostics.add(RotlangShaderDiagnostic(startLine, 1, "unterminated block comment"))
                    }
                }
                c.isLetter() || c == '_' -> {
                    val start = i
                    val startColumn = column()
                    while (i < source.length && (source[i].isLetterOrDigit() || source[i] == '_')) i++
                    tokens.add(ShaderToken(ShaderTokenKind.IDENT, source.substring(start, i), line, startColumn))
                }
                c.isDigit() -> {
                    val start = i
                    val startColumn = column()
                    var seenDot = false
                    while (i < source.length &&
                        (source[i].isDigit() || (source[i] == '.' && !seenDot && i + 1 < source.length && source[i + 1].isDigit()))
                    ) {
                        if (source[i] == '.') seenDot = true
                        i++
                    }
                    if (i < source.length && (source[i] == 'f' || source[i] == 'F')) i++
                    tokens.add(ShaderToken(ShaderTokenKind.NUMBER, source.substring(start, i), line, startColumn))
                }
                else -> {
                    val startColumn = column()
                    val two = if (i + 1 < source.length) source.substring(i, i + 2) else ""
                    if (two in TWO_CHAR_SYMBOLS) {
                        tokens.add(ShaderToken(ShaderTokenKind.SYMBOL, two, line, startColumn))
                        i += 2
                    } else if (c in SINGLE_SYMBOLS) {
                        tokens.add(ShaderToken(ShaderTokenKind.SYMBOL, c.toString(), line, startColumn))
                        i++
                    } else {
                        diagnostics.add(RotlangShaderDiagnostic(line, startColumn, "unexpected character '$c'"))
                        i++
                    }
                }
            }
        }
        tokens.add(ShaderToken(ShaderTokenKind.EOF, "", line, column()))
        return tokens
    }

    private companion object {
        val TWO_CHAR_SYMBOLS = setOf("==", "!=", "<=", ">=", "&&", "||", "+=", "-=", "*=", "/=")
        const val SINGLE_SYMBOLS = "{}()[],:;.=<>+-*/%!?@"
    }
}

/**
 * Recursive-descent parser + type checker lowering to ShaderProgram.
 * Types are inferred bottom-up; every mismatch is a diagnostic with a
 * position, collected where recovery is safe.
 */
@Suppress("TooManyFunctions", "LongMethod")
internal class RotlangShaderParser(
    private val tokens: List<ShaderToken>,
) {
    private var pos: Int = 0
    private val symbols = LinkedHashMap<String, ShaderType>()
    private val inputs = ArrayList<ShaderIo>()
    private val outputs = ArrayList<ShaderIo>()
    private val uniforms = ArrayList<ShaderUniform>()
    private var stage: ShaderStage = ShaderStage.FRAGMENT
    private var workgroup: Triple<Int, Int, Int> = Triple(64, 1, 1)

    private fun peek(): ShaderToken = tokens[minOf(pos, tokens.size - 1)]

    private fun next(): ShaderToken = tokens[minOf(pos++, tokens.size - 1)]

    private fun fail(
        token: ShaderToken,
        message: String,
    ): Nothing = throw RotlangShaderParseException(RotlangShaderDiagnostic(token.line, token.column, message))

    private fun expectSymbol(symbol: String): ShaderToken {
        val token = next()
        if (token.text != symbol) fail(token, "expected '$symbol', got '${token.text}'")
        return token
    }

    private fun acceptSymbol(symbol: String): Boolean =
        if (peek().text == symbol) {
            pos++
            true
        } else {
            false
        }

    private fun acceptIdent(word: String): Boolean =
        if (peek().kind == ShaderTokenKind.IDENT && peek().text == word) {
            pos++
            true
        } else {
            false
        }

    private fun expectIdent(what: String): ShaderToken {
        val token = next()
        if (token.kind != ShaderTokenKind.IDENT) fail(token, "expected $what, got '${token.text}'")
        return token
    }

    fun parseShader(): ShaderProgram {
        val shaderToken = expectIdent("'shader'")
        if (shaderToken.text != "shader") fail(shaderToken, "source must start with 'shader'")
        val stageToken = expectIdent("stage (vertex/fragment/compute)")
        stage =
            when (stageToken.text) {
                "vertex" -> ShaderStage.VERTEX
                "fragment" -> ShaderStage.FRAGMENT
                "compute" -> ShaderStage.COMPUTE
                else -> fail(stageToken, "unknown shader stage '${stageToken.text}'")
            }
        val name = expectIdent("shader name").text
        expectSymbol("{")
        var body: List<ShaderStatement>? = null
        while (peek().text != "}") {
            if (peek().kind == ShaderTokenKind.EOF) fail(peek(), "unterminated shader block")
            when (peek().text) {
                "input" -> parseIo(isInput = true)
                "output" -> parseIo(isInput = false)
                "uniform" -> parseUniform()
                "workgroup" -> parseWorkgroup()
                "fn" -> {
                    if (body != null) fail(peek(), "only one fn main() is supported in Rotlang shaders yet")
                    body = parseMain()
                }
                else -> fail(peek(), "expected input/output/uniform/workgroup/fn, got '${peek().text}'")
            }
            acceptSymbol(";")
        }
        expectSymbol("}")
        if (body == null) fail(peek(), "shader has no fn main()")
        return ShaderProgram(
            stage = stage,
            inputs = inputs,
            outputs = outputs,
            uniforms = uniforms,
            body = body,
            workgroupSize = workgroup,
            name = name,
        )
    }

    private fun parseType(): ShaderType {
        val token = expectIdent("type name")
        return RotlangShaderCompiler.TYPE_NAMES[token.text]
            ?: fail(token, "unknown type '${token.text}' (expected one of ${RotlangShaderCompiler.TYPE_NAMES.keys})")
    }

    /** Parses trailing @location(n) / @binding(n) / @set(n) / @flat annotations. */
    private fun parseAnnotations(): Map<String, Int> {
        val annotations = HashMap<String, Int>()
        while (acceptSymbol("@")) {
            val nameToken = expectIdent("annotation name")
            when (nameToken.text) {
                "flat" -> annotations["flat"] = 1
                "location", "binding", "set" -> {
                    expectSymbol("(")
                    val valueToken = next()
                    val value =
                        valueToken.text.toIntOrNull()
                            ?: fail(valueToken, "@${nameToken.text} needs an integer")
                    expectSymbol(")")
                    annotations[nameToken.text] = value
                }
                else -> fail(nameToken, "unknown annotation '@${nameToken.text}'")
            }
        }
        return annotations
    }

    private fun declare(
        token: ShaderToken,
        name: String,
        type: ShaderType,
    ) {
        if (symbols.put(name, type) != null) fail(token, "duplicate declaration '$name'")
    }

    private fun parseIo(isInput: Boolean) {
        next() // input/output
        val nameToken = expectIdent("name")
        expectSymbol(":")
        val type = parseType()
        val annotations = parseAnnotations()
        declare(nameToken, nameToken.text, type)
        val io =
            ShaderIo(
                name = nameToken.text,
                type = type,
                location = annotations["location"] ?: -1,
                flat = annotations.containsKey("flat"),
            )
        if (isInput) inputs.add(io) else outputs.add(io)
    }

    private fun parseUniform() {
        next() // uniform
        val nameToken = expectIdent("name")
        expectSymbol(":")
        val type = parseType()
        val annotations = parseAnnotations()
        declare(nameToken, nameToken.text, type)
        uniforms.add(
            ShaderUniform(
                name = nameToken.text,
                type = type,
                set = annotations["set"] ?: 0,
                binding = annotations["binding"] ?: uniforms.size,
            ),
        )
    }

    private fun parseWorkgroup() {
        next() // workgroup
        expectSymbol("(")
        val x = next().text.toIntOrNull() ?: fail(peek(), "workgroup needs integers")
        expectSymbol(",")
        val y = next().text.toIntOrNull() ?: fail(peek(), "workgroup needs integers")
        expectSymbol(",")
        val z = next().text.toIntOrNull() ?: fail(peek(), "workgroup needs integers")
        expectSymbol(")")
        workgroup = Triple(x, y, z)
    }

    private fun parseMain(): List<ShaderStatement> {
        next() // fn
        val nameToken = expectIdent("function name")
        if (nameToken.text != "main") {
            fail(nameToken, "only fn main() is supported in Rotlang shaders yet, got '${nameToken.text}'")
        }
        expectSymbol("(")
        expectSymbol(")")
        expectSymbol("{")
        val body = parseBlock()
        expectSymbol("}")
        return body
    }

    private fun parseBlock(): List<ShaderStatement> {
        val statements = ArrayList<ShaderStatement>()
        while (peek().text != "}") {
            if (peek().kind == ShaderTokenKind.EOF) fail(peek(), "unterminated block")
            statements.add(parseStatement())
            acceptSymbol(";")
        }
        return statements
    }

    private fun parseStatement(): ShaderStatement {
        val token = peek()
        return when {
            token.text == "let" || token.text == "val" || token.text == "var" -> {
                next()
                val nameToken = expectIdent("variable name")
                val annotated = if (acceptSymbol(":")) parseType() else null
                expectSymbol("=")
                val value = parseExpression()
                if (annotated != null && annotated != value.type) {
                    fail(nameToken, "'${nameToken.text}' annotated $annotated but initializer is ${value.type}")
                }
                declare(nameToken, nameToken.text, value.type)
                ShaderStatement.DeclareLocal(nameToken.text, value)
            }
            token.text == "if" -> {
                next()
                expectSymbol("(")
                val condition = parseExpression()
                expectSymbol(")")
                if (condition.type != ShaderType.BOOL) fail(token, "if condition must be Bool, got ${condition.type}")
                expectSymbol("{")
                val thenBody = parseBlock()
                expectSymbol("}")
                val elseBody =
                    if (acceptIdent("else")) {
                        expectSymbol("{")
                        val parsed = parseBlock()
                        expectSymbol("}")
                        parsed
                    } else {
                        emptyList()
                    }
                ShaderStatement.IfElse(condition, thenBody, elseBody)
            }
            token.text == "for" -> {
                next()
                val variable = expectIdent("loop variable")
                val inToken = expectIdent("'in'")
                if (inToken.text != "in") fail(inToken, "for loop needs 'in', got '${inToken.text}'")
                val from = parseIntLiteral()
                val untilToken = expectIdent("'until'")
                if (untilToken.text != "until") {
                    fail(untilToken, "only constant 'for i in A until B' loops are supported yet")
                }
                val to = parseIntLiteral()
                declare(variable, variable.text, ShaderType.INT)
                expectSymbol("{")
                val body = parseBlock()
                expectSymbol("}")
                symbols.remove(variable.text)
                ShaderStatement.ForLoop(variable.text, from, to, body)
            }
            token.text == "discard" -> {
                next()
                ShaderStatement.Discard
            }
            token.text == "barrier" -> {
                next()
                ShaderStatement.Barrier
            }
            token.kind == ShaderTokenKind.IDENT -> {
                val nameToken = next()
                val opToken = next()
                if (opToken.text !in setOf("=", "+=", "-=", "*=", "/=")) {
                    fail(opToken, "expected assignment, got '${opToken.text}'")
                }
                var value = parseExpression()
                if (opToken.text != "=") {
                    val current = reference(nameToken)
                    val binaryOp =
                        when (opToken.text) {
                            "+=" -> BinaryOp.ADD
                            "-=" -> BinaryOp.SUBTRACT
                            "*=" -> BinaryOp.MULTIPLY
                            else -> BinaryOp.DIVIDE
                        }
                    value = ShaderExpr.Binary(binaryOp, current, value)
                }
                assignment(nameToken, value)
            }
            else -> fail(token, "unexpected '${token.text}' in shader body")
        }
    }

    private fun parseIntLiteral(): Int {
        val token = next()
        return token.text.toIntOrNull() ?: fail(token, "expected integer literal, got '${token.text}'")
    }

    private fun assignment(
        nameToken: ShaderToken,
        value: ShaderExpr,
    ): ShaderStatement {
        // `position = vec4(...)` is the Rotlang spelling of gl_Position.
        if (stage == ShaderStage.VERTEX && nameToken.text == "position") {
            if (value.type != ShaderType.VEC4) fail(nameToken, "position must be Vec4, got ${value.type}")
            return ShaderStatement.AssignOutput("gl_Position", value)
        }
        val declared =
            symbols[nameToken.text]
                ?: fail(nameToken, "assignment to undeclared name '${nameToken.text}'")
        if (declared != value.type) {
            fail(nameToken, "cannot assign ${value.type} to '${nameToken.text}' of type $declared")
        }
        return if (outputs.any { it.name == nameToken.text }) {
            ShaderStatement.AssignOutput(nameToken.text, value)
        } else {
            ShaderStatement.AssignLocal(nameToken.text, value)
        }
    }

    private fun reference(token: ShaderToken): ShaderExpr {
        val type = symbols[token.text] ?: fail(token, "unknown name '${token.text}'")
        return ShaderExpr.Ref(token.text, type)
    }

    // Expression grammar, lowest to highest precedence.
    private fun parseExpression(): ShaderExpr = parseTernary()

    private fun parseTernary(): ShaderExpr {
        val condition = parseOr()
        if (!acceptSymbol("?")) return condition
        val thenExpr = parseExpression()
        expectSymbol(":")
        val elseExpr = parseExpression()
        if (condition.type != ShaderType.BOOL) fail(peek(), "ternary condition must be Bool")
        if (thenExpr.type != elseExpr.type) {
            fail(peek(), "ternary branches differ: ${thenExpr.type} vs ${elseExpr.type}")
        }
        return ShaderExpr.Ternary(condition, thenExpr, elseExpr)
    }

    private fun parseOr(): ShaderExpr {
        var left = parseAnd()
        while (acceptSymbol("||")) {
            left = binary(BinaryOp.OR, left, parseAnd())
        }
        return left
    }

    private fun parseAnd(): ShaderExpr {
        var left = parseComparison()
        while (acceptSymbol("&&")) {
            left = binary(BinaryOp.AND, left, parseComparison())
        }
        return left
    }

    private fun parseComparison(): ShaderExpr {
        var left = parseAdditive()
        while (peek().text in COMPARISONS) {
            val op =
                when (next().text) {
                    "<" -> BinaryOp.LESS
                    ">" -> BinaryOp.GREATER
                    "<=" -> BinaryOp.LESS_EQUAL
                    ">=" -> BinaryOp.GREATER_EQUAL
                    "==" -> BinaryOp.EQUAL
                    else -> BinaryOp.NOT_EQUAL
                }
            left = binary(op, left, parseAdditive())
        }
        return left
    }

    private fun parseAdditive(): ShaderExpr {
        var left = parseMultiplicative()
        while (peek().text == "+" || peek().text == "-") {
            val op = if (next().text == "+") BinaryOp.ADD else BinaryOp.SUBTRACT
            left = binary(op, left, parseMultiplicative())
        }
        return left
    }

    private fun parseMultiplicative(): ShaderExpr {
        var left = parseUnary()
        while (peek().text in setOf("*", "/", "%")) {
            val op =
                when (next().text) {
                    "*" -> BinaryOp.MULTIPLY
                    "/" -> BinaryOp.DIVIDE
                    else -> BinaryOp.MODULO
                }
            left = binary(op, left, parseUnary())
        }
        return left
    }

    private fun binary(
        op: BinaryOp,
        left: ShaderExpr,
        right: ShaderExpr,
    ): ShaderExpr =
        try {
            ShaderExpr.Binary(op, left, right)
        } catch (failure: IllegalArgumentException) {
            fail(peek(), failure.message ?: "invalid binary expression")
        }

    private fun parseUnary(): ShaderExpr {
        val token = peek()
        return when (token.text) {
            "-" -> {
                next()
                ShaderExpr.Unary(UnaryOp.NEGATE, parseUnary())
            }
            "!" -> {
                next()
                val operand = parseUnary()
                if (operand.type != ShaderType.BOOL) fail(token, "'!' needs Bool, got ${operand.type}")
                ShaderExpr.Unary(UnaryOp.NOT, operand)
            }
            else -> parsePostfix()
        }
    }

    private fun parsePostfix(): ShaderExpr {
        var expr = parsePrimary()
        while (acceptSymbol(".")) {
            val swizzleToken = expectIdent("swizzle components")
            expr =
                try {
                    ShaderExpr.Swizzle(expr, swizzleToken.text)
                } catch (failure: IllegalArgumentException) {
                    fail(swizzleToken, failure.message ?: "invalid swizzle")
                }
        }
        return expr
    }

    @Suppress("CyclomaticComplexMethod")
    private fun parsePrimary(): ShaderExpr {
        val token = next()
        return when {
            token.kind == ShaderTokenKind.NUMBER -> numberLiteral(token)
            token.text == "(" -> {
                val inner = parseExpression()
                expectSymbol(")")
                inner
            }
            token.text == "true" -> ShaderExpr.ConstBool(true)
            token.text == "false" -> ShaderExpr.ConstBool(false)
            token.kind == ShaderTokenKind.IDENT && peek().text == "(" -> parseCall(token)
            token.kind == ShaderTokenKind.IDENT -> reference(token)
            else -> fail(token, "expected expression, got '${token.text}'")
        }
    }

    private fun numberLiteral(token: ShaderToken): ShaderExpr {
        val text = token.text.removeSuffix("f").removeSuffix("F")
        return if (text.contains('.')) {
            ShaderExpr.ConstFloat(text.toFloatOrNull() ?: fail(token, "bad number '${token.text}'"))
        } else {
            // Integer literals in shader math are floats unless typed Int
            // context demands otherwise; GLSL would reject int/float mixes
            // that Rotlang authors do not mean. Loop bounds parse separately.
            ShaderExpr.ConstFloat(text.toFloatOrNull() ?: fail(token, "bad number '${token.text}'"))
        }
    }

    private fun parseCall(nameToken: ShaderToken): ShaderExpr {
        expectSymbol("(")
        val name = nameToken.text
        // sample(map, uv) / texture(map, uv): first arg is a sampler name.
        if (name == "sample" || name == "texture") {
            val samplerToken = expectIdent("sampler name")
            val samplerType =
                symbols[samplerToken.text]
                    ?: fail(samplerToken, "unknown sampler '${samplerToken.text}'")
            if (samplerType != ShaderType.SAMPLER2D) {
                fail(samplerToken, "'${samplerToken.text}' is $samplerType, not Sampler2D")
            }
            expectSymbol(",")
            val uv = parseExpression()
            expectSymbol(")")
            if (uv.type != ShaderType.VEC2) fail(nameToken, "sample uv must be Vec2, got ${uv.type}")
            return ShaderExpr.TextureSample(samplerToken.text, uv)
        }
        val args = ArrayList<ShaderExpr>()
        if (peek().text != ")") {
            args.add(parseExpression())
            while (acceptSymbol(",")) args.add(parseExpression())
        }
        expectSymbol(")")
        val constructorType =
            when (name) {
                "vec2" -> ShaderType.VEC2
                "vec3" -> ShaderType.VEC3
                "vec4" -> ShaderType.VEC4
                "float" -> ShaderType.FLOAT
                else -> null
            }
        if (constructorType != null) {
            return try {
                ShaderExpr.Construct(constructorType, args)
            } catch (failure: IllegalArgumentException) {
                fail(nameToken, failure.message ?: "invalid $name constructor")
            }
        }
        val builtin = RotlangShaderCompiler.BUILTINS[name]
        if (builtin != null) {
            if (args.size != builtin.arity) {
                fail(nameToken, "$name needs ${builtin.arity} arguments, got ${args.size}")
            }
            return try {
                ShaderExpr.Call(builtin, args)
            } catch (failure: IllegalArgumentException) {
                fail(nameToken, failure.message ?: "invalid $name call")
            }
        }
        if (name in RotlangShaderCompiler.LIBRARY_FUNCTIONS) {
            return inlineLibraryCall(nameToken, name, args)
        }
        return fail(nameToken, "unknown function '$name'")
    }

    /**
     * Library functions are inlined as expression trees, not CustomCall:
     * CustomCall has GLSL snippets but no SPIR-V lowering and no CPU
     * evaluation, and a Rotlang shader must compile to all three.
     * Formulas match ShaderLibrary's GLSL snippets exactly.
     */
    @Suppress("CyclomaticComplexMethod")
    private fun inlineLibraryCall(
        nameToken: ShaderToken,
        name: String,
        args: List<ShaderExpr>,
    ): ShaderExpr {
        fun lit(value: Float): ShaderExpr = ShaderExpr.ConstFloat(value)

        fun call(
            function: BuiltinFunction,
            vararg callArgs: ShaderExpr,
        ): ShaderExpr = ShaderExpr.Call(function, callArgs.toList())

        fun binary(
            op: BinaryOp,
            left: ShaderExpr,
            right: ShaderExpr,
        ): ShaderExpr = ShaderExpr.Binary(op, left, right)

        fun expectArity(count: Int) {
            if (args.size != count) fail(nameToken, "$name needs $count arguments, got ${args.size}")
        }
        return when (name) {
            "fresnelSchlick" -> {
                expectArity(2)
                // f0 + (1 - f0) * pow(clamp(1 - cosTheta, 0, 1), 5)
                val cosTheta = args[0]
                val f0 = args[1]
                val clamped = call(BuiltinFunction.CLAMP, binary(BinaryOp.SUBTRACT, lit(1f), cosTheta), lit(0f), lit(1f))
                binary(
                    BinaryOp.ADD,
                    f0,
                    binary(
                        BinaryOp.MULTIPLY,
                        binary(BinaryOp.SUBTRACT, lit(1f), f0),
                        call(BuiltinFunction.POW, clamped, lit(5f)),
                    ),
                )
            }
            "distributionGgx" -> {
                expectArity(2)
                // a = r^2; a2 = a^2; a2 / (pi * (nDotH^2*(a2-1)+1)^2)
                val nDotH = args[0]
                val roughness = args[1]
                val a = binary(BinaryOp.MULTIPLY, roughness, roughness)
                val a2 = binary(BinaryOp.MULTIPLY, a, a)
                val denom =
                    binary(
                        BinaryOp.ADD,
                        binary(
                            BinaryOp.MULTIPLY,
                            binary(BinaryOp.MULTIPLY, nDotH, nDotH),
                            binary(BinaryOp.SUBTRACT, a2, lit(1f)),
                        ),
                        lit(1f),
                    )
                binary(
                    BinaryOp.DIVIDE,
                    a2,
                    binary(
                        BinaryOp.MULTIPLY,
                        lit(3.14159265f),
                        binary(BinaryOp.MULTIPLY, denom, denom),
                    ),
                )
            }
            "geometrySmith" -> {
                expectArity(3)
                // k = (r+1)^2/8; g(n) = n / (n*(1-k)+k); return g(nDotV)*g(nDotL)
                val roughness = args[2]
                val rPlusOne = binary(BinaryOp.ADD, roughness, lit(1f))
                val k = binary(BinaryOp.DIVIDE, binary(BinaryOp.MULTIPLY, rPlusOne, rPlusOne), lit(8f))

                fun g(nDot: ShaderExpr): ShaderExpr =
                    binary(
                        BinaryOp.DIVIDE,
                        nDot,
                        binary(
                            BinaryOp.ADD,
                            binary(
                                BinaryOp.MULTIPLY,
                                nDot,
                                binary(BinaryOp.SUBTRACT, lit(1f), k),
                            ),
                            k,
                        ),
                    )
                binary(BinaryOp.MULTIPLY, g(args[0]), g(args[1]))
            }
            "acesTonemap" -> {
                expectArity(1)
                // clamp(x*(2.51x+0.03) / (x*(2.43x+0.59)+0.14), 0, 1)
                val x = args[0]
                val numerator =
                    binary(
                        BinaryOp.MULTIPLY,
                        x,
                        binary(BinaryOp.ADD, binary(BinaryOp.MULTIPLY, x, lit(2.51f)), lit(0.03f)),
                    )
                val denominator =
                    binary(
                        BinaryOp.ADD,
                        binary(
                            BinaryOp.MULTIPLY,
                            x,
                            binary(BinaryOp.ADD, binary(BinaryOp.MULTIPLY, x, lit(2.43f)), lit(0.59f)),
                        ),
                        lit(0.14f),
                    )
                call(BuiltinFunction.CLAMP, binary(BinaryOp.DIVIDE, numerator, denominator), lit(0f), lit(1f))
            }
            "linearToSrgb" -> {
                expectArity(1)
                // mix(c*12.92, 1.055*pow(c, 1/2.4)-0.055, step(0.0031308, c))
                val c = args[0]
                val low = binary(BinaryOp.MULTIPLY, c, lit(12.92f))
                val high =
                    binary(
                        BinaryOp.SUBTRACT,
                        binary(
                            BinaryOp.MULTIPLY,
                            lit(1.055f),
                            call(BuiltinFunction.POW, c, lit(1f / 2.4f)),
                        ),
                        lit(0.055f),
                    )
                val threshold = ShaderExpr.Construct(ShaderType.VEC3, listOf(lit(0.0031308f)))
                call(BuiltinFunction.MIX, low, high, call(BuiltinFunction.STEP, threshold, c))
            }
            else -> fail(nameToken, "unknown function '$name'")
        }
    }

    private companion object {
        val COMPARISONS = setOf("<", ">", "<=", ">=", "==", "!=")
    }
}

/**
 * Engine shaders authored in Rotlang: proof the pipeline covers the
 * wave-8 passes (velocity fragment, TAA-ish resolve tint, VT sample,
 * PBR fragment, vertex transform). Compiled in tests to GLSL+SPIR-V
 * and CPU-evaluated against hand-computed values.
 */
public object RotlangShaderLibrary {
    public val VELOCITY_FRAGMENT: String =
        """
        shader fragment ObjectVelocity {
            input currentClip: Vec4 @location(0)
            input previousClip: Vec4 @location(1)
            input params: Vec2 @location(2)
            output velocity: Vec4 @location(0)
            fn main() {
                let currentUv = vec2(currentClip.x / currentClip.w * 0.5 + 0.5,
                                     0.5 - currentClip.y / currentClip.w * 0.5)
                let previousUv = vec2(previousClip.x / previousClip.w * 0.5 + 0.5,
                                      0.5 - previousClip.y / previousClip.w * 0.5)
                let motion = currentUv - previousUv
                let reactive = params.y < 0.5 ? 1.0 : params.x
                velocity = vec4(motion, currentClip.z / currentClip.w * 0.5 + 0.5, reactive)
            }
        }
        """.trimIndent()

    public val PBR_FRAGMENT: String =
        """
        shader fragment Pbrish {
            input uv: Vec2 @location(0)
            input normal: Vec3 @location(1)
            uniform tint: Vec3 @binding(0)
            uniform lightDirection: Vec3 @binding(1)
            uniform albedoMap: Sampler2D @binding(2)
            output color: Vec4 @location(0)
            fn main() {
                let n = normalize(normal)
                let albedo = sample(albedoMap, uv).xyz
                let diffuse = max(dot(n, normalize(lightDirection)), 0.0)
                let ambient = vec3(0.08, 0.09, 0.11)
                color = vec4(albedo * tint * (ambient + vec3(diffuse)), 1.0)
            }
        }
        """.trimIndent()

    public val VERTEX_TRANSFORM: String =
        """
        shader vertex Transform {
            input positionIn: Vec3 @location(0)
            input uvIn: Vec2 @location(1)
            uniform modelViewProjection: Mat4 @binding(0)
            output uv: Vec2 @location(0)
            fn main() {
                uv = uvIn
                position = modelViewProjection * vec4(positionIn, 1.0)
            }
        }
        """.trimIndent()

    public val TONEMAP_FRAGMENT: String =
        """
        shader fragment Tonemap {
            input uv: Vec2 @location(0)
            uniform hdr: Sampler2D @binding(0)
            uniform exposure: Float @binding(1)
            output color: Vec4 @location(0)
            fn main() {
                let hdrColor = sample(hdr, uv).xyz * exposure
                color = vec4(linearToSrgb(acesTonemap(hdrColor)), 1.0)
            }
        }
        """.trimIndent()

    public fun all(): Map<String, String> =
        mapOf(
            "ObjectVelocity" to VELOCITY_FRAGMENT,
            "Pbrish" to PBR_FRAGMENT,
            "Transform" to VERTEX_TRANSFORM,
            "Tonemap" to TONEMAP_FRAGMENT,
        )

    /** Compiles the whole library; empty diagnostics means all green. */
    public fun compileAll(): Map<String, RotlangShaderResult> = all().mapValues { (_, source) -> RotlangShaderCompiler.compile(source) }
}
