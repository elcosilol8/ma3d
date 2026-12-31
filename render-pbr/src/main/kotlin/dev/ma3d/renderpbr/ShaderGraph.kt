package dev.ma3d.renderpbr

/**
 * Typed shader graph: one authoring model that lowers to GLSL 450, to SPIR-V
 * (see Spirv.kt) and to a CPU evaluator, so a material can be tested without
 * a GPU and still ship to a real backend unchanged.
 *
 * Expressions are immutable and structurally comparable, which enables
 * constant folding, algebraic simplification and common-subexpression
 * extraction before code generation.
 */

public enum class ShaderType(
    public val glslName: String,
    public val components: Int,
) {
    FLOAT("float", 1),
    VEC2("vec2", 2),
    VEC3("vec3", 3),
    VEC4("vec4", 4),
    INT("int", 1),
    IVEC2("ivec2", 2),
    IVEC3("ivec3", 3),
    IVEC4("ivec4", 4),
    BOOL("bool", 1),
    MAT3("mat3", 9),
    MAT4("mat4", 16),
    SAMPLER2D("sampler2D", 0),
    IMAGE2D("image2D", 0),
    ;

    public val isScalar: Boolean get() = components == 1
    public val isVector: Boolean get() = this in setOf(VEC2, VEC3, VEC4, IVEC2, IVEC3, IVEC4)
    public val isMatrix: Boolean get() = this == MAT3 || this == MAT4
    public val isFloatFamily: Boolean get() = this in setOf(FLOAT, VEC2, VEC3, VEC4, MAT3, MAT4)
    public val isIntFamily: Boolean get() = this in setOf(INT, IVEC2, IVEC3, IVEC4)

    public companion object {
        public fun floatVector(components: Int): ShaderType =
            when (components) {
                1 -> FLOAT
                2 -> VEC2
                3 -> VEC3
                4 -> VEC4
                else -> throw IllegalArgumentException("no float vector with $components components")
            }

        public fun fromFormat(format: GpuFormat): ShaderType =
            when (format) {
                GpuFormat.R32_FLOAT -> FLOAT
                GpuFormat.RG32_FLOAT -> VEC2
                GpuFormat.RGB32_FLOAT -> VEC3
                GpuFormat.RGBA32_FLOAT -> VEC4
                GpuFormat.R32_UINT -> INT
                else -> throw IllegalArgumentException("format $format has no direct shader type")
            }
    }
}

public enum class BinaryOp(
    public val glsl: String,
) {
    ADD("+"),
    SUBTRACT("-"),
    MULTIPLY("*"),
    DIVIDE("/"),
    MODULO("%"),
    LESS("<"),
    GREATER(">"),
    LESS_EQUAL("<="),
    GREATER_EQUAL(">="),
    EQUAL("=="),
    NOT_EQUAL("!="),
    AND("&&"),
    OR("||"),
}

public enum class UnaryOp(
    public val glsl: String,
) {
    NEGATE("-"),
    NOT("!"),
}

/** Built-in functions with known signatures, shared by GLSL gen and CPU eval. */
public enum class BuiltinFunction(
    public val glslName: String,
    public val arity: Int,
) {
    SIN("sin", 1),
    COS("cos", 1),
    TAN("tan", 1),
    SQRT("sqrt", 1),
    EXP("exp", 1),
    LOG("log", 1),
    ABS("abs", 1),
    FLOOR("floor", 1),
    FRACT("fract", 1),
    NORMALIZE("normalize", 1),
    LENGTH("length", 1),
    POW("pow", 2),
    MIN("min", 2),
    MAX("max", 2),
    DOT("dot", 2),
    CROSS("cross", 2),
    DISTANCE("distance", 2),
    STEP("step", 2),
    REFLECT("reflect", 2),
    CLAMP("clamp", 3),
    MIX("mix", 3),
    SMOOTHSTEP("smoothstep", 3),
    FMA("fma", 3),
}

public sealed class ShaderExpr {
    public abstract val type: ShaderType

    public data class ConstFloat(
        public val value: Float,
    ) : ShaderExpr() {
        override val type: ShaderType get() = ShaderType.FLOAT
    }

    public class ConstVec(
        public val values: FloatArray,
    ) : ShaderExpr() {
        init {
            require(values.size in 2..4) { "ConstVec needs 2..4 components" }
        }

        override val type: ShaderType get() = ShaderType.floatVector(values.size)

        override fun equals(other: Any?): Boolean = other is ConstVec && values.contentEquals(other.values)

        override fun hashCode(): Int = values.contentHashCode()

        override fun toString(): String = "ConstVec(${values.joinToString()})"
    }

    public data class ConstInt(
        public val value: Int,
    ) : ShaderExpr() {
        override val type: ShaderType get() = ShaderType.INT
    }

    public data class ConstBool(
        public val value: Boolean,
    ) : ShaderExpr() {
        override val type: ShaderType get() = ShaderType.BOOL
    }

    /** Reference to an input, uniform, local or output by name. */
    public data class Ref(
        public val name: String,
        override val type: ShaderType,
    ) : ShaderExpr()

    public data class Binary(
        public val op: BinaryOp,
        public val left: ShaderExpr,
        public val right: ShaderExpr,
    ) : ShaderExpr() {
        init {
            require(left.type != ShaderType.SAMPLER2D && right.type != ShaderType.SAMPLER2D) { "samplers are not arithmetic" }
            if (op == BinaryOp.AND || op == BinaryOp.OR) {
                require(left.type == ShaderType.BOOL && right.type == ShaderType.BOOL) { "logical ops need bool operands" }
            } else if (op in setOf(BinaryOp.LESS, BinaryOp.GREATER, BinaryOp.LESS_EQUAL, BinaryOp.GREATER_EQUAL)) {
                require(left.type.isScalar && right.type.isScalar) { "comparisons need scalar operands" }
            } else if (op != BinaryOp.EQUAL && op != BinaryOp.NOT_EQUAL) {
                require(compatible(left.type, right.type)) { "incompatible operand types ${left.type} and ${right.type}" }
            }
        }

        override val type: ShaderType
            get() =
                when (op) {
                    BinaryOp.LESS, BinaryOp.GREATER, BinaryOp.LESS_EQUAL, BinaryOp.GREATER_EQUAL,
                    BinaryOp.EQUAL, BinaryOp.NOT_EQUAL, BinaryOp.AND, BinaryOp.OR,
                    -> ShaderType.BOOL
                    else -> resultType(left.type, right.type)
                }

        public companion object {
            /** Scalar broadcasts against vectors/matrices; same-family vectors must match size. */
            public fun compatible(
                a: ShaderType,
                b: ShaderType,
            ): Boolean =
                a == b ||
                    a.isScalar ||
                    b.isScalar ||
                    (a.isMatrix && b.isVector) ||
                    (b.isMatrix && a.isVector) ||
                    (a.isMatrix && b.isMatrix)

            public fun resultType(
                a: ShaderType,
                b: ShaderType,
            ): ShaderType =
                when {
                    a == b -> a
                    a.isMatrix && b.isVector -> ShaderType.floatVector(if (a == ShaderType.MAT4) 4 else 3)
                    b.isMatrix && a.isVector -> ShaderType.floatVector(if (b == ShaderType.MAT4) 4 else 3)
                    a.isScalar -> b
                    b.isScalar -> a
                    else -> a
                }
        }
    }

    public data class Unary(
        public val op: UnaryOp,
        public val operand: ShaderExpr,
    ) : ShaderExpr() {
        init {
            if (op == UnaryOp.NOT) require(operand.type == ShaderType.BOOL) { "! needs bool" }
        }

        override val type: ShaderType get() = operand.type
    }

    public data class Call(
        public val function: BuiltinFunction,
        public val args: List<ShaderExpr>,
    ) : ShaderExpr() {
        init {
            require(args.size == function.arity) { "${function.glslName} needs ${function.arity} args, got ${args.size}" }
            if (function == BuiltinFunction.CROSS) {
                require(args.all { it.type == ShaderType.VEC3 }) { "cross needs vec3 operands" }
            }
            if (function == BuiltinFunction.DOT || function == BuiltinFunction.DISTANCE) {
                require(args[0].type == args[1].type) { "${function.glslName} operands must match" }
            }
        }

        override val type: ShaderType
            get() =
                when (function) {
                    BuiltinFunction.LENGTH, BuiltinFunction.DOT, BuiltinFunction.DISTANCE -> ShaderType.FLOAT
                    BuiltinFunction.CROSS -> ShaderType.VEC3
                    else -> args[0].type
                }
    }

    /** User/library function call (e.g. the PBR helpers in [ShaderLibrary]). */
    public data class CustomCall(
        public val name: String,
        public val returnType: ShaderType,
        public val args: List<ShaderExpr>,
    ) : ShaderExpr() {
        override val type: ShaderType get() = returnType
    }

    public data class Swizzle(
        public val operand: ShaderExpr,
        public val components: String,
    ) : ShaderExpr() {
        init {
            require(components.isNotEmpty() && components.length <= 4) { "swizzle length must be 1..4" }
            require(operand.type.isVector || operand.type.isScalar) { "cannot swizzle ${operand.type}" }
            val sets = listOf("xyzw", "rgba", "stpq")
            require(sets.any { set -> components.all { it in set } }) { "swizzle '$components' mixes component sets" }
            val maxIndex = operand.type.components - 1
            for (component in components) {
                val index = maxOf("xyzw".indexOf(component), "rgba".indexOf(component), "stpq".indexOf(component))
                require(index in 0..maxIndex) { "swizzle component '$component' out of range for ${operand.type}" }
            }
        }

        override val type: ShaderType get() = ShaderType.floatVector(components.length)
    }

    public data class Construct(
        override val type: ShaderType,
        public val args: List<ShaderExpr>,
    ) : ShaderExpr() {
        init {
            require(type.isVector || type.isScalar) { "can only construct scalar/vector types" }
            val total = args.sumOf { it.type.components }
            require(total == type.components || (args.size == 1 && args[0].type.isScalar)) {
                "constructing $type needs ${type.components} components, got $total"
            }
        }
    }

    public data class TextureSample(
        public val samplerName: String,
        public val uv: ShaderExpr,
        public val lod: ShaderExpr? = null,
    ) : ShaderExpr() {
        init {
            require(uv.type == ShaderType.VEC2) { "texture uv must be vec2" }
        }

        override val type: ShaderType get() = ShaderType.VEC4
    }

    public data class Ternary(
        public val condition: ShaderExpr,
        public val thenExpr: ShaderExpr,
        public val elseExpr: ShaderExpr,
    ) : ShaderExpr() {
        init {
            require(condition.type == ShaderType.BOOL) { "ternary condition must be bool" }
            require(thenExpr.type == elseExpr.type) { "ternary branches must have the same type" }
        }

        override val type: ShaderType get() = thenExpr.type
    }

    /** Children in evaluation order; leaves return an empty list. */
    public fun children(): List<ShaderExpr> =
        when (this) {
            is Binary -> listOf(left, right)
            is Unary -> listOf(operand)
            is Call -> args
            is CustomCall -> args
            is Swizzle -> listOf(operand)
            is Construct -> args
            is TextureSample -> listOfNotNull(uv, lod)
            is Ternary -> listOf(condition, thenExpr, elseExpr)
            else -> emptyList()
        }

    /** Rebuilds this node with transformed children (bottom-up passes). */
    public fun mapChildren(transform: (ShaderExpr) -> ShaderExpr): ShaderExpr =
        when (this) {
            is Binary -> Binary(op, transform(left), transform(right))
            is Unary -> Unary(op, transform(operand))
            is Call -> Call(function, args.map(transform))
            is CustomCall -> CustomCall(name, returnType, args.map(transform))
            is Swizzle -> Swizzle(transform(operand), components)
            is Construct -> Construct(type, args.map(transform))
            is TextureSample -> TextureSample(samplerName, transform(uv), lod?.let(transform))
            is Ternary -> Ternary(transform(condition), transform(thenExpr), transform(elseExpr))
            else -> this
        }

    public fun nodeCount(): Int = 1 + children().sumOf { it.nodeCount() }

    public fun collectRefs(): Set<String> {
        val refs = HashSet<String>()

        fun walk(expr: ShaderExpr) {
            if (expr is Ref) refs.add(expr.name)
            if (expr is TextureSample) refs.add(expr.samplerName)
            expr.children().forEach(::walk)
        }
        walk(this)
        return refs
    }

    public operator fun plus(other: ShaderExpr): ShaderExpr = Binary(BinaryOp.ADD, this, other)

    public operator fun minus(other: ShaderExpr): ShaderExpr = Binary(BinaryOp.SUBTRACT, this, other)

    public operator fun times(other: ShaderExpr): ShaderExpr = Binary(BinaryOp.MULTIPLY, this, other)

    public operator fun div(other: ShaderExpr): ShaderExpr = Binary(BinaryOp.DIVIDE, this, other)

    public operator fun unaryMinus(): ShaderExpr = Unary(UnaryOp.NEGATE, this)

    public operator fun plus(value: Float): ShaderExpr = this + ConstFloat(value)

    public operator fun minus(value: Float): ShaderExpr = this - ConstFloat(value)

    public operator fun times(value: Float): ShaderExpr = this * ConstFloat(value)

    public operator fun div(value: Float): ShaderExpr = this / ConstFloat(value)
}

public fun floatLit(value: Float): ShaderExpr = ShaderExpr.ConstFloat(value)

public fun vec2Lit(
    x: Float,
    y: Float,
): ShaderExpr = ShaderExpr.ConstVec(floatArrayOf(x, y))

public fun vec3Lit(
    x: Float,
    y: Float,
    z: Float,
): ShaderExpr = ShaderExpr.ConstVec(floatArrayOf(x, y, z))

public fun vec4Lit(
    x: Float,
    y: Float,
    z: Float,
    w: Float,
): ShaderExpr = ShaderExpr.ConstVec(floatArrayOf(x, y, z, w))

public fun ref(
    name: String,
    type: ShaderType,
): ShaderExpr = ShaderExpr.Ref(name, type)

public fun builtin(
    function: BuiltinFunction,
    vararg args: ShaderExpr,
): ShaderExpr = ShaderExpr.Call(function, args.toList())

public sealed interface ShaderStatement {
    public data class DeclareLocal(
        public val name: String,
        public val value: ShaderExpr,
    ) : ShaderStatement

    public data class AssignLocal(
        public val name: String,
        public val value: ShaderExpr,
    ) : ShaderStatement

    public data class AssignOutput(
        public val name: String,
        public val value: ShaderExpr,
    ) : ShaderStatement

    public data class IfElse(
        public val condition: ShaderExpr,
        public val thenBody: List<ShaderStatement>,
        public val elseBody: List<ShaderStatement> = emptyList(),
    ) : ShaderStatement

    public data class ForLoop(
        public val variable: String,
        public val from: Int,
        public val toExclusive: Int,
        public val body: List<ShaderStatement>,
    ) : ShaderStatement

    public data object Discard : ShaderStatement

    public data object Barrier : ShaderStatement

    public data class ImageStore(
        public val imageName: String,
        public val coord: ShaderExpr,
        public val value: ShaderExpr,
    ) : ShaderStatement
}

public data class ShaderIo(
    public val name: String,
    public val type: ShaderType,
    public val location: Int = -1,
    public val flat: Boolean = false,
)

public data class ShaderUniform(
    public val name: String,
    public val type: ShaderType,
    public val set: Int = 0,
    public val binding: Int = 0,
    public val arraySize: Int = 1,
) {
    init {
        require(set >= 0 && binding >= 0 && arraySize > 0) { "uniform set/binding/arraySize out of range" }
    }

    public val descriptorKind: DescriptorKind
        get() =
            when (type) {
                ShaderType.SAMPLER2D -> DescriptorKind.COMBINED_TEXTURE_SAMPLER
                ShaderType.IMAGE2D -> DescriptorKind.STORAGE_TEXTURE
                else -> DescriptorKind.UNIFORM_BUFFER
            }
}

public class ShaderProgram(
    public val stage: ShaderStage,
    public val inputs: List<ShaderIo> = emptyList(),
    public val outputs: List<ShaderIo> = emptyList(),
    public val uniforms: List<ShaderUniform> = emptyList(),
    public val body: List<ShaderStatement> = emptyList(),
    public val workgroupSize: Triple<Int, Int, Int> = Triple(64, 1, 1),
    public val name: String = "shader",
) {
    /** Names visible to expressions, with their declared types. */
    public fun symbolTable(): Map<String, ShaderType> {
        val symbols = LinkedHashMap<String, ShaderType>()
        inputs.forEach { symbols[it.name] = it.type }
        outputs.forEach { symbols[it.name] = it.type }
        uniforms.forEach { symbols[it.name] = it.type }
        if (stage == ShaderStage.VERTEX) symbols["gl_Position"] = ShaderType.VEC4
        if (stage == ShaderStage.COMPUTE) {
            symbols["gl_GlobalInvocationID"] = ShaderType.IVEC3
            symbols["gl_LocalInvocationID"] = ShaderType.IVEC3
            symbols["gl_WorkGroupID"] = ShaderType.IVEC3
        }
        if (stage == ShaderStage.FRAGMENT) {
            symbols["gl_FragCoord"] = ShaderType.VEC4
            symbols["gl_FrontFacing"] = ShaderType.BOOL
        }

        fun collectLocals(statements: List<ShaderStatement>) {
            for (statement in statements) {
                when (statement) {
                    is ShaderStatement.DeclareLocal -> symbols[statement.name] = statement.value.type
                    is ShaderStatement.IfElse -> {
                        collectLocals(statement.thenBody)
                        collectLocals(statement.elseBody)
                    }
                    is ShaderStatement.ForLoop -> {
                        symbols[statement.variable] = ShaderType.INT
                        collectLocals(statement.body)
                    }
                    else -> Unit
                }
            }
        }
        collectLocals(body)
        return symbols
    }

    /** All semantic errors; empty means the program is well-formed. */

    @Suppress("CyclomaticComplexMethod")
    public fun validate(): List<String> {
        val errors = ArrayList<String>()
        val reserved =
            setOf(
                "float",
                "vec2",
                "vec3",
                "vec4",
                "int",
                "bool",
                "void",
                "uniform",
                "layout",
                "in",
                "out",
                "return",
                "if",
                "else",
                "for",
            )
        val declared = inputs.map { it.name } + outputs.map { it.name } + uniforms.map { it.name }
        if (declared.distinct().size != declared.size) errors.add("duplicate declaration name")
        for (name in declared) {
            if (name in reserved || name.startsWith("gl_")) errors.add("illegal name '$name'")
            if (!name.matches(Regex("[A-Za-z_][A-Za-z0-9_]*"))) errors.add("invalid identifier '$name'")
        }
        val locations = inputs.filter { it.location >= 0 }.map { it.location }
        if (locations.distinct().size != locations.size) errors.add("duplicate input location")
        val bindings = uniforms.map { it.set to it.binding }
        if (bindings.distinct().size != bindings.size) errors.add("duplicate uniform set/binding")
        if (stage == ShaderStage.COMPUTE && (inputs.isNotEmpty() || outputs.isNotEmpty())) {
            errors.add("compute shaders have no stage inputs/outputs")
        }
        val symbols = symbolTable()
        val writtenOutputs = HashSet<String>()

        fun checkExpr(
            expr: ShaderExpr,
            where: String,
        ) {
            for (refName in expr.collectRefs()) {
                if (refName !in symbols) errors.add("unknown symbol '$refName' in $where")
            }
        }

        fun checkBody(statements: List<ShaderStatement>) {
            for (statement in statements) {
                when (statement) {
                    is ShaderStatement.DeclareLocal -> checkExpr(statement.value, "local ${statement.name}")
                    is ShaderStatement.AssignLocal -> {
                        checkExpr(statement.value, "assign ${statement.name}")
                        val expected = symbols[statement.name]
                        if (expected == null) {
                            errors.add("assign to undeclared local '${statement.name}'")
                        } else if (expected != statement.value.type) {
                            errors.add("assign ${statement.name}: ${statement.value.type} != declared $expected")
                        }
                    }
                    is ShaderStatement.AssignOutput -> {
                        checkExpr(statement.value, "output ${statement.name}")
                        writtenOutputs.add(statement.name)
                        val expected = symbols[statement.name]
                        if (expected == null) {
                            errors.add("assign to undeclared output '${statement.name}'")
                        } else if (expected != statement.value.type) {
                            errors.add("output ${statement.name}: ${statement.value.type} != declared $expected")
                        }
                    }
                    is ShaderStatement.IfElse -> {
                        checkExpr(statement.condition, "if condition")
                        if (statement.condition.type != ShaderType.BOOL) errors.add("if condition must be bool")
                        checkBody(statement.thenBody)
                        checkBody(statement.elseBody)
                    }
                    is ShaderStatement.ForLoop -> {
                        if (statement.toExclusive <= statement.from) errors.add("for loop ${statement.variable} has empty range")
                        checkBody(statement.body)
                    }
                    is ShaderStatement.Discard -> if (stage != ShaderStage.FRAGMENT) errors.add("discard only valid in fragment shaders")
                    is ShaderStatement.Barrier -> if (stage != ShaderStage.COMPUTE) errors.add("barrier only valid in compute shaders")
                    is ShaderStatement.ImageStore -> {
                        checkExpr(statement.coord, "imageStore coord")
                        checkExpr(statement.value, "imageStore value")
                        if (symbols[statement.imageName] != ShaderType.IMAGE2D) {
                            errors.add(
                                "imageStore " +
                                    "target '${statement.imageName}' is not an image",
                            )
                        }
                    }
                }
            }
        }
        checkBody(body)
        if (stage == ShaderStage.VERTEX && "gl_Position" !in writtenOutputs) errors.add("vertex shader never writes gl_Position")
        if (stage == ShaderStage.FRAGMENT) {
            for (output in outputs) {
                if (output.name !in writtenOutputs) errors.add("fragment output '${output.name}' never written")
            }
        }
        return errors
    }

    /** Descriptor layouts implied by the uniforms, grouped by set index. */
    public fun descriptorLayouts(): List<DescriptorSetLayout> {
        val bySet = uniforms.groupBy { it.set }
        val maxSet = bySet.keys.maxOrNull() ?: return emptyList()
        return (0..maxSet).map { set ->
            DescriptorSetLayout(
                (bySet[set] ?: emptyList()).map { uniform ->
                    DescriptorBinding(uniform.binding, uniform.descriptorKind, uniform.arraySize, setOf(stage))
                },
            )
        }
    }

    /** Checks vertex inputs against a [VertexLayout] (location + component count). */
    public fun checkVertexLayout(layout: VertexLayout): List<String> {
        val errors = ArrayList<String>()
        for (input in inputs) {
            if (input.location < 0) continue
            val attribute = layout.attribute(input.location)
            if (attribute == null) {
                errors.add("input '${input.name}' location ${input.location} missing from vertex layout")
            } else if (attribute.format.components != input.type.components) {
                errors.add(
                    "input '${input.name}' has ${input.type.components} " +
                        "components, layout format ${attribute.format} has ${attribute.format.components}",
                )
            }
        }
        return errors
    }

    public fun nodeCount(): Int {
        var total = 0

        fun walk(statements: List<ShaderStatement>) {
            for (statement in statements) {
                total +=
                    when (statement) {
                        is ShaderStatement.DeclareLocal -> statement.value.nodeCount()
                        is ShaderStatement.AssignLocal -> statement.value.nodeCount()
                        is ShaderStatement.AssignOutput -> statement.value.nodeCount()
                        is ShaderStatement.IfElse ->
                            statement.condition.nodeCount().also {
                                walk(statement.thenBody)
                                walk(statement.elseBody)
                            }
                        is ShaderStatement.ForLoop -> 1.also { walk(statement.body) }
                        is ShaderStatement.ImageStore -> statement.coord.nodeCount() + statement.value.nodeCount()
                        else -> 1
                    }
            }
        }
        walk(body)
        return total
    }
}

/** Optimization passes over expression trees and whole programs. */
