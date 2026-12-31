package dev.ma3d.renderpbr

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

public object ShaderOptimizer {
    /** Constant folding + algebraic identities, applied bottom-up. */

    @Suppress("CyclomaticComplexMethod")
    public fun simplify(expr: ShaderExpr): ShaderExpr {
        val folded = expr.mapChildren(::simplify)
        val constValue = ShaderEvaluator.tryConst(folded)
        if (constValue != null && folded !is ShaderExpr.ConstFloat && folded !is ShaderExpr.ConstVec) {
            return if (constValue.size == 1) ShaderExpr.ConstFloat(constValue[0]) else ShaderExpr.ConstVec(constValue)
        }
        if (folded is ShaderExpr.Binary) {
            val left = folded.left
            val right = folded.right
            when (folded.op) {
                BinaryOp.ADD -> {
                    if (isZero(right)) return left
                    if (isZero(left)) return right
                }
                BinaryOp.SUBTRACT -> if (isZero(right)) return left
                BinaryOp.MULTIPLY -> {
                    if (isZero(left) || isZero(right)) {
                        return if (folded.type.isScalar) {
                            ShaderExpr.ConstFloat(0f)
                        } else {
                            ShaderExpr.ConstVec(FloatArray(folded.type.components))
                        }
                    }
                    if (isOne(right)) return left
                    if (isOne(left)) return right
                }
                BinaryOp.DIVIDE -> if (isOne(right)) return left
                else -> Unit
            }
        }
        if (folded is ShaderExpr.Unary && folded.op == UnaryOp.NEGATE) {
            val inner = folded.operand
            if (inner is ShaderExpr.Unary && inner.op == UnaryOp.NEGATE) return inner.operand
        }
        if (folded is ShaderExpr.Swizzle) {
            val identity =
                when (folded.operand.type.components) {
                    2 -> "xy"
                    3 -> "xyz"
                    4 -> "xyzw"
                    else -> "x"
                }
            if (folded.components == identity) return folded.operand
        }
        if (folded is ShaderExpr.Ternary) {
            val condition = folded.condition
            if (condition is ShaderExpr.ConstBool) return if (condition.value) folded.thenExpr else folded.elseExpr
        }
        return folded
    }

    private fun isZero(expr: ShaderExpr): Boolean =
        (expr is ShaderExpr.ConstFloat && expr.value == 0f) ||
            (expr is ShaderExpr.ConstVec && expr.values.all { it == 0f })

    private fun isOne(expr: ShaderExpr): Boolean =
        (expr is ShaderExpr.ConstFloat && expr.value == 1f) ||
            (expr is ShaderExpr.ConstVec && expr.values.all { it == 1f })

    /** Subexpressions occurring at least [minUses] times, largest first (CSE candidates). */
    public fun commonSubexpressions(
        roots: List<ShaderExpr>,
        minUses: Int = 2,
    ): List<Pair<ShaderExpr, Int>> {
        val counts = HashMap<ShaderExpr, Int>()

        fun walk(expr: ShaderExpr) {
            if (expr.children().isNotEmpty() && expr !is ShaderExpr.Ref) {
                counts[expr] = (counts[expr] ?: 0) + 1
            }
            expr.children().forEach(::walk)
        }
        roots.forEach(::walk)
        return counts.entries
            .filter { it.value >= minUses }
            .map { it.key to it.value }
            .sortedWith(compareByDescending<Pair<ShaderExpr, Int>> { it.first.nodeCount() }.thenByDescending { it.second })
    }

    /** Removes locals that nothing reads (iteratively, so chains collapse). */
    public fun eliminateDeadLocals(program: ShaderProgram): ShaderProgram {
        var body = program.body
        var changed = true
        while (changed) {
            changed = false
            val used = HashSet<String>()

            fun collect(statements: List<ShaderStatement>) {
                for (statement in statements) {
                    when (statement) {
                        is ShaderStatement.DeclareLocal -> used.addAll(statement.value.collectRefs())
                        is ShaderStatement.AssignLocal -> used.addAll(statement.value.collectRefs())
                        is ShaderStatement.AssignOutput -> used.addAll(statement.value.collectRefs())
                        is ShaderStatement.IfElse -> {
                            used.addAll(statement.condition.collectRefs())
                            collect(statement.thenBody)
                            collect(statement.elseBody)
                        }
                        is ShaderStatement.ForLoop -> collect(statement.body)
                        is ShaderStatement.ImageStore -> {
                            used.addAll(statement.coord.collectRefs())
                            used.addAll(statement.value.collectRefs())
                        }
                        else -> Unit
                    }
                }
            }
            collect(body)
            val filtered =
                body.filter { statement ->
                    val keep = statement !is ShaderStatement.DeclareLocal || statement.name in used
                    if (!keep) changed = true
                    keep
                }
            body = filtered
        }
        return ShaderProgram(program.stage, program.inputs, program.outputs, program.uniforms, body, program.workgroupSize, program.name)
    }

    public fun optimize(program: ShaderProgram): ShaderProgram {
        fun mapStatements(statements: List<ShaderStatement>): List<ShaderStatement> =
            statements.map { statement ->
                when (statement) {
                    is ShaderStatement.DeclareLocal -> statement.copy(value = simplify(statement.value))
                    is ShaderStatement.AssignLocal -> statement.copy(value = simplify(statement.value))
                    is ShaderStatement.AssignOutput -> statement.copy(value = simplify(statement.value))
                    is ShaderStatement.IfElse ->
                        statement.copy(
                            condition = simplify(statement.condition),
                            thenBody = mapStatements(statement.thenBody),
                            elseBody = mapStatements(statement.elseBody),
                        )
                    is ShaderStatement.ForLoop -> statement.copy(body = mapStatements(statement.body))
                    is ShaderStatement.ImageStore ->
                        statement.copy(
                            coord = simplify(statement.coord),
                            value = simplify(statement.value),
                        )
                    else -> statement
                }
            }
        val simplified =
            ShaderProgram(
                program.stage,
                program.inputs,
                program.outputs,
                program.uniforms,
                mapStatements(program.body),
                program.workgroupSize,
                program.name,
            )
        return eliminateDeadLocals(simplified)
    }
}

/**
 * CPU evaluator for shader expressions. Values are component arrays
 * (scalar = size 1). Texture samples go through a caller-supplied function,
 * so the same graph that generates GLSL can shade pixels on the CPU.
 */
public object ShaderEvaluator {
    public fun evaluate(
        expr: ShaderExpr,
        env: Map<String, FloatArray>,
        textureSample: (String, Float, Float) -> FloatArray = { _, _, _ -> floatArrayOf(1f, 0f, 1f, 1f) },
    ): FloatArray =
        when (expr) {
            is ShaderExpr.ConstFloat -> floatArrayOf(expr.value)
            is ShaderExpr.ConstVec -> expr.values.copyOf()
            is ShaderExpr.ConstInt -> floatArrayOf(expr.value.toFloat())
            is ShaderExpr.ConstBool -> floatArrayOf(if (expr.value) 1f else 0f)
            is ShaderExpr.Ref ->
                env[expr.name]?.copyOf()
                    ?: throw IllegalArgumentException("no value bound for '${expr.name}'")
            is ShaderExpr.Binary -> binary(expr, env, textureSample)
            is ShaderExpr.Unary -> {
                val value = evaluate(expr.operand, env, textureSample)
                when (expr.op) {
                    UnaryOp.NEGATE -> FloatArray(value.size) { -value[it] }
                    UnaryOp.NOT -> floatArrayOf(if (value[0] == 0f) 1f else 0f)
                }
            }
            is ShaderExpr.Call -> call(expr, env, textureSample)
            is ShaderExpr.CustomCall -> throw IllegalArgumentException("cannot CPU-evaluate custom call '${expr.name}'")
            is ShaderExpr.Swizzle -> {
                val value = evaluate(expr.operand, env, textureSample)
                FloatArray(expr.components.length) { i ->
                    val component = expr.components[i]
                    val index = maxOf("xyzw".indexOf(component), "rgba".indexOf(component), "stpq".indexOf(component))
                    value[index]
                }
            }
            is ShaderExpr.Construct -> {
                if (expr.args.size == 1 && expr.args[0].type.isScalar) {
                    val scalar = evaluate(expr.args[0], env, textureSample)[0]
                    FloatArray(expr.type.components) { scalar }
                } else {
                    val out = FloatArray(expr.type.components)
                    var offset = 0
                    for (arg in expr.args) {
                        val value = evaluate(arg, env, textureSample)
                        value.copyInto(out, offset)
                        offset += value.size
                    }
                    out
                }
            }
            is ShaderExpr.TextureSample -> {
                val uv = evaluate(expr.uv, env, textureSample)
                textureSample(expr.samplerName, uv[0], uv[1])
            }
            is ShaderExpr.Ternary -> {
                val condition = evaluate(expr.condition, env, textureSample)[0]
                evaluate(if (condition != 0f) expr.thenExpr else expr.elseExpr, env, textureSample)
            }
        }

    /** Evaluates a whole program body; returns output name -> value. */
    public fun runProgram(
        program: ShaderProgram,
        env: Map<String, FloatArray>,
        textureSample: (String, Float, Float) -> FloatArray = { _, _, _ -> floatArrayOf(1f, 0f, 1f, 1f) },
    ): Map<String, FloatArray> {
        val scope = HashMap(env)
        val outputs = LinkedHashMap<String, FloatArray>()

        fun run(statements: List<ShaderStatement>) {
            for (statement in statements) {
                when (statement) {
                    is ShaderStatement.DeclareLocal -> scope[statement.name] = evaluate(statement.value, scope, textureSample)
                    is ShaderStatement.AssignLocal -> scope[statement.name] = evaluate(statement.value, scope, textureSample)
                    is ShaderStatement.AssignOutput -> outputs[statement.name] = evaluate(statement.value, scope, textureSample)
                    is ShaderStatement.IfElse -> {
                        val condition = evaluate(statement.condition, scope, textureSample)[0]
                        run(if (condition != 0f) statement.thenBody else statement.elseBody)
                    }
                    is ShaderStatement.ForLoop -> {
                        for (i in statement.from until statement.toExclusive) {
                            scope[statement.variable] = floatArrayOf(i.toFloat())
                            run(statement.body)
                        }
                    }
                    else -> Unit
                }
            }
        }
        run(program.body)
        return outputs
    }

    /** Constant value of an expression, or null when it depends on inputs. */
    public fun tryConst(expr: ShaderExpr): FloatArray? =
        if (expr.collectRefs().isEmpty() && expr !is ShaderExpr.CustomCall) {
            runCatching { evaluate(expr, emptyMap()) }.getOrNull()
        } else {
            null
        }

    private fun broadcast(
        a: FloatArray,
        b: FloatArray,
        size: Int,
        op: (Float, Float) -> Float,
    ): FloatArray = FloatArray(size) { i -> op(a[minOf(i, a.size - 1)], b[minOf(i, b.size - 1)]) }

    @Suppress("CyclomaticComplexMethod")
    private fun binary(
        expr: ShaderExpr.Binary,
        env: Map<String, FloatArray>,
        textureSample: (String, Float, Float) -> FloatArray,
    ): FloatArray {
        val left = evaluate(expr.left, env, textureSample)
        val right = evaluate(expr.right, env, textureSample)
        return when (expr.op) {
            BinaryOp.ADD -> broadcast(left, right, expr.type.components) { a, b -> a + b }
            BinaryOp.SUBTRACT -> broadcast(left, right, expr.type.components) { a, b -> a - b }
            BinaryOp.MULTIPLY -> {
                if (expr.left.type.isMatrix && expr.right.type.isVector) {
                    matrixTimesVector(left, right, expr.right.type.components)
                } else {
                    broadcast(left, right, expr.type.components) { a, b -> a * b }
                }
            }
            BinaryOp.DIVIDE -> broadcast(left, right, expr.type.components) { a, b -> a / b }
            BinaryOp.MODULO -> broadcast(left, right, expr.type.components) { a, b -> a % b }
            BinaryOp.LESS -> floatArrayOf(if (left[0] < right[0]) 1f else 0f)
            BinaryOp.GREATER -> floatArrayOf(if (left[0] > right[0]) 1f else 0f)
            BinaryOp.LESS_EQUAL -> floatArrayOf(if (left[0] <= right[0]) 1f else 0f)
            BinaryOp.GREATER_EQUAL -> floatArrayOf(if (left[0] >= right[0]) 1f else 0f)
            BinaryOp.EQUAL -> floatArrayOf(if (left.contentEquals(right)) 1f else 0f)
            BinaryOp.NOT_EQUAL -> floatArrayOf(if (left.contentEquals(right)) 0f else 1f)
            BinaryOp.AND -> floatArrayOf(if (left[0] != 0f && right[0] != 0f) 1f else 0f)
            BinaryOp.OR -> floatArrayOf(if (left[0] != 0f || right[0] != 0f) 1f else 0f)
        }
    }

    /** Column-major matrix (GLSL layout) times vector. */
    private fun matrixTimesVector(
        matrix: FloatArray,
        vector: FloatArray,
        size: Int,
    ): FloatArray =
        FloatArray(size) { row ->
            var sum = 0f
            for (col in 0 until size) sum += matrix[col * size + row] * vector[col]
            sum
        }

    @Suppress("CyclomaticComplexMethod")
    private fun call(
        expr: ShaderExpr.Call,
        env: Map<String, FloatArray>,
        textureSample: (String, Float, Float) -> FloatArray,
    ): FloatArray {
        val args = expr.args.map { evaluate(it, env, textureSample) }

        fun componentwise(op: (Float) -> Float): FloatArray = FloatArray(args[0].size) { op(args[0][it]) }

        fun pairwise(op: (Float, Float) -> Float): FloatArray = broadcast(args[0], args[1], maxOf(args[0].size, args[1].size), op)
        return when (expr.function) {
            BuiltinFunction.SIN -> componentwise { sin(it) }
            BuiltinFunction.COS -> componentwise { cos(it) }
            BuiltinFunction.TAN -> componentwise { kotlin.math.tan(it) }
            BuiltinFunction.SQRT -> componentwise { sqrt(it) }
            BuiltinFunction.EXP -> componentwise { exp(it) }
            BuiltinFunction.LOG -> componentwise { ln(it) }
            BuiltinFunction.ABS -> componentwise { abs(it) }
            BuiltinFunction.FLOOR -> componentwise { floor(it) }
            BuiltinFunction.FRACT -> componentwise { it - floor(it) }
            BuiltinFunction.LENGTH -> floatArrayOf(sqrt(args[0].sumOf { (it * it).toDouble() }).toFloat())
            BuiltinFunction.NORMALIZE -> {
                val length = sqrt(args[0].sumOf { (it * it).toDouble() }).toFloat()
                FloatArray(args[0].size) { args[0][it] / length }
            }
            BuiltinFunction.POW -> pairwise { a, b -> a.pow(b) }
            BuiltinFunction.MIN -> pairwise { a, b -> minOf(a, b) }
            BuiltinFunction.MAX -> pairwise { a, b -> maxOf(a, b) }
            BuiltinFunction.DOT -> floatArrayOf(args[0].indices.sumOf { (args[0][it] * args[1][it]).toDouble() }.toFloat())
            BuiltinFunction.DISTANCE ->
                floatArrayOf(
                    sqrt(
                        args[0].indices.sumOf {
                            val d = args[0][it] - args[1][it]
                            (d * d).toDouble()
                        },
                    ).toFloat(),
                )
            BuiltinFunction.CROSS ->
                floatArrayOf(
                    args[0][1] * args[1][2] - args[0][2] * args[1][1],
                    args[0][2] * args[1][0] - args[0][0] * args[1][2],
                    args[0][0] * args[1][1] - args[0][1] * args[1][0],
                )
            BuiltinFunction.STEP -> pairwise { edge, x -> if (x < edge) 0f else 1f }
            BuiltinFunction.REFLECT -> {
                val dot = args[0].indices.sumOf { (args[0][it] * args[1][it]).toDouble() }.toFloat()
                FloatArray(args[0].size) { args[0][it] - 2f * dot * args[1][it] }
            }
            BuiltinFunction.CLAMP ->
                FloatArray(args[0].size) {
                    args[0][it].coerceIn(args[1][minOf(it, args[1].size - 1)], args[2][minOf(it, args[2].size - 1)])
                }
            BuiltinFunction.MIX ->
                FloatArray(args[0].size) {
                    val t = args[2][minOf(it, args[2].size - 1)]
                    args[0][it] * (1f - t) + args[1][it] * t
                }
            BuiltinFunction.SMOOTHSTEP ->
                FloatArray(args[2].size) {
                    val edge0 = args[0][minOf(it, args[0].size - 1)]
                    val edge1 = args[1][minOf(it, args[1].size - 1)]
                    val t = ((args[2][it] - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
                    t * t * (3f - 2f * t)
                }
            BuiltinFunction.FMA -> FloatArray(args[0].size) { args[0][it] * args[1][it] + args[2][minOf(it, args[2].size - 1)] }
        }
    }
}

/** Reusable GLSL helper snippets, included only when referenced. */
public object ShaderLibrary {
    public val SNIPPETS: Map<String, String> =
        mapOf(
            "fresnelSchlick" to
                "vec3 fresnelSchlick(float cosTheta, vec3 f0) {\n" +
                "    return f0 + (1.0 - f0) * pow(clamp(1.0 - cosTheta, 0.0, 1.0), 5.0);\n}",
            "distributionGgx" to
                "float distributionGgx(float nDotH, float roughness) {\n" +
                "    float a = roughness * roughness;\n    float a2 = a * a;\n" +
                "    float denom = nDotH * nDotH * (a2 - 1.0) + 1.0;\n" +
                "    return a2 / (3.14159265 * denom * denom);\n}",
            "geometrySmith" to
                "float geometrySmith(float nDotV, float nDotL, float roughness) {\n" +
                "    float r = roughness + 1.0;\n    float k = r * r / 8.0;\n" +
                "    float gv = nDotV / (nDotV * (1.0 - k) + k);\n" +
                "    float gl = nDotL / (nDotL * (1.0 - k) + k);\n    return gv * gl;\n}",
            "acesTonemap" to
                "vec3 acesTonemap(vec3 x) {\n" +
                "    return clamp((x * (2.51 * x + 0.03)) / (x * (2.43 * x + 0.59) + 0.14), 0.0, 1.0);\n}",
            "linearToSrgb" to
                "vec3 linearToSrgb(vec3 c) {\n" +
                "    return mix(c * 12.92, 1.055 * pow(c, vec3(1.0 / 2.4)) - 0.055, step(vec3(0.0031308), c));\n}",
        )
}

/** Deterministic GLSL 450 generation from a [ShaderProgram]. */
public object GlslGenerator {
    // detekt: GLSL emission pipeline; splitting would scatter one dispatch table.
    @Suppress("CyclomaticComplexMethod")
    public fun generate(
        program: ShaderProgram,
        extractCommonSubexpressions: Boolean = true,
    ): String {
        val errors = program.validate()
        require(errors.isEmpty()) { "invalid shader program: ${errors.joinToString("; ")}" }
        val out = StringBuilder()
        out.appendLine("#version 450")
        out.appendLine("// generated by Ma3d ShaderGraph: ${program.name} (${program.stage})")
        if (program.stage == ShaderStage.COMPUTE) {
            val (x, y, z) = program.workgroupSize
            out.appendLine("layout(local_size_x = $x, local_size_y = $y, local_size_z = $z) in;")
        }
        for (input in program.inputs) {
            val layout = if (input.location >= 0) "layout(location = ${input.location}) " else ""
            val flat = if (input.flat) "flat " else ""
            out.appendLine("${layout}${flat}in ${input.type.glslName} ${input.name};")
        }
        for (output in program.outputs) {
            val layout = if (output.location >= 0) "layout(location = ${output.location}) " else ""
            val flat = if (output.flat) "flat " else ""
            out.appendLine("${layout}${flat}out ${output.type.glslName} ${output.name};")
        }
        for (uniform in program.uniforms) {
            val array = if (uniform.arraySize > 1) "[${uniform.arraySize}]" else ""
            val format = if (uniform.type == ShaderType.IMAGE2D) ", rgba16f" else ""
            out.appendLine(
                "layout(set = ${uniform.set}, binding = ${uniform.binding}$format) uniform ${uniform.type.glslName} ${uniform.name}$array;",
            )
        }
        val usedLibrary = LinkedHashSet<String>()

        fun collectCalls(expr: ShaderExpr) {
            if (expr is ShaderExpr.CustomCall && expr.name in ShaderLibrary.SNIPPETS) usedLibrary.add(expr.name)
            expr.children().forEach(::collectCalls)
        }

        fun collectFromBody(statements: List<ShaderStatement>) {
            for (statement in statements) {
                when (statement) {
                    is ShaderStatement.DeclareLocal -> collectCalls(statement.value)
                    is ShaderStatement.AssignLocal -> collectCalls(statement.value)
                    is ShaderStatement.AssignOutput -> collectCalls(statement.value)
                    is ShaderStatement.IfElse -> {
                        collectCalls(statement.condition)
                        collectFromBody(statement.thenBody)
                        collectFromBody(statement.elseBody)
                    }
                    is ShaderStatement.ForLoop -> collectFromBody(statement.body)
                    is ShaderStatement.ImageStore -> {
                        collectCalls(statement.coord)
                        collectCalls(statement.value)
                    }
                    else -> Unit
                }
            }
        }
        collectFromBody(program.body)
        for (name in usedLibrary.sorted()) {
            out.appendLine()
            out.appendLine(ShaderLibrary.SNIPPETS.getValue(name))
        }
        out.appendLine()
        out.appendLine("void main() {")
        val cse = if (extractCommonSubexpressions) planCse(program) else emptyMap()
        for ((expr, temp) in cse.entries.sortedBy { it.value }) {
            out.appendLine("    ${expr.type.glslName} $temp = ${exprToGlsl(expr, cse, topLevel = true)};")
        }
        emitBody(program.body, 1, cse, out)
        out.appendLine("}")
        return out.toString()
    }

    private fun planCse(program: ShaderProgram): Map<ShaderExpr, String> {
        val roots = ArrayList<ShaderExpr>()

        fun collect(statements: List<ShaderStatement>) {
            for (statement in statements) {
                when (statement) {
                    is ShaderStatement.DeclareLocal -> roots.add(statement.value)
                    is ShaderStatement.AssignLocal -> roots.add(statement.value)
                    is ShaderStatement.AssignOutput -> roots.add(statement.value)
                    is ShaderStatement.IfElse -> {
                        roots.add(statement.condition)
                        collect(statement.thenBody)
                        collect(statement.elseBody)
                    }
                    is ShaderStatement.ForLoop -> collect(statement.body)
                    is ShaderStatement.ImageStore -> {
                        roots.add(statement.coord)
                        roots.add(statement.value)
                    }
                    else -> Unit
                }
            }
        }
        collect(program.body)
        val candidates =
            ShaderOptimizer
                .commonSubexpressions(roots)
                .filter { (expr, _) -> expr.nodeCount() >= 3 && expr !is ShaderExpr.TextureSample }
        val chosen = LinkedHashMap<ShaderExpr, String>()
        for ((expr, _) in candidates) {
            if (chosen.keys.any { it == expr }) continue
            chosen[expr] = "cse${chosen.size}"
            if (chosen.size >= 16) break
        }
        return chosen
    }

    private fun emitBody(
        statements: List<ShaderStatement>,
        indent: Int,
        cse: Map<ShaderExpr, String>,
        out: StringBuilder,
    ) {
        val pad = "    ".repeat(indent)
        for (statement in statements) {
            when (statement) {
                is ShaderStatement.DeclareLocal ->
                    out.appendLine("$pad${statement.value.type.glslName} ${statement.name} = ${exprToGlsl(statement.value, cse)};")
                is ShaderStatement.AssignLocal ->
                    out.appendLine("$pad${statement.name} = ${exprToGlsl(statement.value, cse)};")
                is ShaderStatement.AssignOutput ->
                    out.appendLine("$pad${statement.name} = ${exprToGlsl(statement.value, cse)};")
                is ShaderStatement.IfElse -> {
                    out.appendLine("${pad}if (${exprToGlsl(statement.condition, cse)}) {")
                    emitBody(statement.thenBody, indent + 1, cse, out)
                    if (statement.elseBody.isNotEmpty()) {
                        out.appendLine("$pad} else {")
                        emitBody(statement.elseBody, indent + 1, cse, out)
                    }
                    out.appendLine("$pad}")
                }
                is ShaderStatement.ForLoop -> {
                    out.appendLine(
                        "${pad}for (int ${statement.variable} = ${statement.from}; " +
                            "${statement.variable} < ${statement.toExclusive}; ${statement.variable}++) {",
                    )
                    emitBody(statement.body, indent + 1, cse, out)
                    out.appendLine("$pad}")
                }
                is ShaderStatement.Discard -> out.appendLine("${pad}discard;")
                is ShaderStatement.Barrier -> out.appendLine("${pad}barrier();")
                is ShaderStatement.ImageStore ->
                    out.appendLine(
                        "${pad}imageStore(${statement.imageName}, " +
                            "ivec2(${exprToGlsl(statement.coord, cse)}), ${exprToGlsl(statement.value, cse)});",
                    )
            }
        }
    }

    public fun exprToGlsl(
        expr: ShaderExpr,
        cse: Map<ShaderExpr, String> = emptyMap(),
        topLevel: Boolean = false,
    ): String {
        if (!topLevel) cse[expr]?.let { return it }
        return when (expr) {
            is ShaderExpr.ConstFloat -> formatFloat(expr.value)
            is ShaderExpr.ConstVec ->
                "${expr.type.glslName}(${expr.values.joinToString(", ") { formatFloat(it) }})"
            is ShaderExpr.ConstInt -> expr.value.toString()
            is ShaderExpr.ConstBool -> expr.value.toString()
            is ShaderExpr.Ref -> expr.name
            is ShaderExpr.Binary ->
                "(${exprToGlsl(expr.left, cse)} ${expr.op.glsl} ${exprToGlsl(expr.right, cse)})"
            is ShaderExpr.Unary -> "(${expr.op.glsl}${exprToGlsl(expr.operand, cse)})"
            is ShaderExpr.Call ->
                "${expr.function.glslName}(${expr.args.joinToString(", ") { exprToGlsl(it, cse) }})"
            is ShaderExpr.CustomCall ->
                "${expr.name}(${expr.args.joinToString(", ") { exprToGlsl(it, cse) }})"
            is ShaderExpr.Swizzle -> "${exprToGlsl(expr.operand, cse)}.${expr.components}"
            is ShaderExpr.Construct ->
                "${expr.type.glslName}(${expr.args.joinToString(", ") { exprToGlsl(it, cse) }})"
            is ShaderExpr.TextureSample ->
                if (expr.lod == null) {
                    "texture(${expr.samplerName}, ${exprToGlsl(expr.uv, cse)})"
                } else {
                    "textureLod(${expr.samplerName}, ${exprToGlsl(expr.uv, cse)}, ${exprToGlsl(expr.lod, cse)})"
                }
            is ShaderExpr.Ternary ->
                "(${exprToGlsl(expr.condition, cse)} ? ${exprToGlsl(expr.thenExpr, cse)} : ${exprToGlsl(expr.elseExpr, cse)})"
        }
    }

    private fun formatFloat(value: Float): String {
        require(value.isFinite()) { "non-finite float literal in shader" }
        val text = value.toString()
        return if ('.' in text || 'E' in text || 'e' in text) text else "$text.0"
    }
}
