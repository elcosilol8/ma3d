package dev.ma3d.rotlang.vm

/**
 * Rich static types of Rotlang, layered over the erased [RotType] used by the
 * bytecode runtime checks.
 *
 * Grammar: `Int`, `List<Int>`, `Map<String, Float>`, `Int?` (nullable),
 * `Int | String` (union), `(Int, Float) -> Bool` (function), and type
 * variables `T` declared by generic functions `fn id<T>(x: T) -> T`.
 * Assignability: Int widens to Float, `T` fits `T?`, a union member fits the
 * union, `Null` fits any nullable, `Any` fits and accepts everything, and
 * containers are covariant (`List<Int>` fits `List<Float>` and `List<Any>`).
 */
public sealed interface TypeExpr {
    public data class Named(
        public val name: String,
    ) : TypeExpr

    public data class Generic(
        public val name: String,
        public val arguments: List<TypeExpr>,
    ) : TypeExpr

    public data class Nullable(
        public val inner: TypeExpr,
    ) : TypeExpr

    public data class Union(
        public val members: List<TypeExpr>,
    ) : TypeExpr

    /**
     * `(Int) -> Bool`, or `suspend (Int) -> Bool` when [suspend] is set.
     * [parameterNames] carries the declared parameter names when they are
     * known statically (lambda literals, function references); it is empty
     * for types written as annotations, where named-argument calls are
     * resolved against the actual closure at runtime instead. Names are
     * not part of assignability: a callable fits a slot by shape, and the
     * names only decide how a named call at that slot is checked.
     */
    public data class FunctionType(
        public val parameters: List<TypeExpr>,
        public val returnType: TypeExpr,
        public val suspend: Boolean = false,
        public val parameterNames: List<String> = emptyList(),
    ) : TypeExpr

    public data class Variable(
        public val name: String,
    ) : TypeExpr

    /** Erased runtime type for bytecode store/return validation. */
    public fun erased(): RotType =
        when (this) {
            is Named -> RotType.fromName(name) ?: RotType.ANY
            is Generic ->
                when (name) {
                    "List" -> RotType.LIST
                    "Map" -> RotType.MAP
                    else -> RotType.ANY
                }
            is Nullable -> RotType.ANY // null must pass; the rich check validates the rest
            is Union -> {
                val erasedMembers = members.map { it.erased() }.distinct()
                if (erasedMembers.size == 1) erasedMembers[0] else RotType.ANY
            }
            is FunctionType -> RotType.FUNCTION
            is Variable -> RotType.ANY
        }

    public fun render(): String =
        when (this) {
            is Named -> name
            is Generic -> "$name<${arguments.joinToString(", ") { it.render() }}>"
            is Nullable ->
                when (inner) {
                    is Union, is FunctionType -> "(${inner.render()})?"
                    else -> "${inner.render()}?"
                }
            is Union -> members.joinToString(" | ") { it.render() }
            is FunctionType ->
                (if (suspend) "suspend " else "") +
                    "(${
                        parameters
                            .mapIndexed { index, type ->
                                val paramName = parameterNames.getOrNull(index)
                                if (paramName != null) "$paramName: ${type.render()}" else type.render()
                            }.joinToString(", ")
                    }) -> ${returnType.render()}"
            is Variable -> name
        }

    /** Type variable names occurring in this type. */
    public fun variables(): Set<String> =
        when (this) {
            is Variable -> setOf(name)
            is Generic -> arguments.flatMap { it.variables() }.toSet()
            is Nullable -> inner.variables()
            is Union -> members.flatMap { it.variables() }.toSet()
            is FunctionType ->
                (parameters.flatMap { it.variables() } + returnType.variables()).toSet()
            is Named -> emptySet()
        }

    /** Substitutes type variables using [bindings]; unbound variables stay. */
    public fun substitute(bindings: Map<String, TypeExpr>): TypeExpr =
        when (this) {
            is Variable -> bindings[name] ?: this
            is Generic -> Generic(name, arguments.map { it.substitute(bindings) })
            is Nullable -> Nullable(inner.substitute(bindings))
            is Union -> unionOf(members.map { it.substitute(bindings) })
            is FunctionType ->
                FunctionType(
                    parameters.map { it.substitute(bindings) },
                    returnType.substitute(bindings),
                    suspend,
                    parameterNames,
                )
            is Named -> this
        }

    public companion object {
        public val INT: TypeExpr = Named("Int")
        public val FLOAT: TypeExpr = Named("Float")
        public val BOOL: TypeExpr = Named("Bool")
        public val STRING: TypeExpr = Named("String")
        public val UNIT: TypeExpr = Named("Unit")
        public val NULL: TypeExpr = Named("Null")
        public val ANY: TypeExpr = Named("Any")

        public fun listOf(element: TypeExpr): TypeExpr = Generic("List", kotlin.collections.listOf(element))

        public fun mapOf(value: TypeExpr): TypeExpr = Generic("Map", kotlin.collections.listOf(STRING, value))

        public fun nullable(inner: TypeExpr): TypeExpr =
            when (inner) {
                is Nullable -> inner
                ANY -> ANY
                NULL -> NULL
                else -> Nullable(inner)
            }

        /** Normalised union: flattens, dedupes, absorbs Null into Nullable, collapses singletons. */
        public fun unionOf(members: List<TypeExpr>): TypeExpr {
            val flat = mutableListOf<TypeExpr>()
            var hasNull = false
            for (member in members) {
                when (member) {
                    is Union -> flat += member.members
                    NULL -> hasNull = true
                    is Nullable -> {
                        hasNull = true
                        flat += member.inner
                    }
                    else -> flat += member
                }
            }
            val distinct = flat.distinct()
            if (distinct.any { it == ANY }) return ANY
            // Int is absorbed by Float in a union (widening).
            val absorbed = if (FLOAT in distinct) distinct - INT else distinct
            val base =
                when (absorbed.size) {
                    0 -> return NULL
                    1 -> absorbed[0]
                    else -> Union(absorbed)
                }
            return if (hasNull) nullable(base) else base
        }

        /** Least upper bound used for inference (list elements, match branches, returns). */
        public fun join(
            left: TypeExpr,
            right: TypeExpr,
        ): TypeExpr =
            when {
                left == right -> left
                left == ANY || right == ANY -> ANY
                isAssignableRich(left, right) -> right
                isAssignableRich(right, left) -> left
                left is Generic &&
                    right is Generic &&
                    left.name == right.name &&
                    left.arguments.size == right.arguments.size ->
                    Generic(
                        left.name,
                        left.arguments.zip(right.arguments).map { (a, b) -> join(a, b) },
                    )
                else -> unionOf(listOf(left, right))
            }

        /** Parses a type expression from text; null when invalid. Used by tooling and hosts. */
        public fun parse(text: String): TypeExpr? {
            val parser = TypeParser(text)
            val result = parser.parseType() ?: return null
            parser.skipSpaces()
            return if (parser.atEnd()) result else null
        }
    }
}

/** True when a value of type [actual] may be used where [expected] is required. */
public fun isAssignableRich(
    actual: TypeExpr,
    expected: TypeExpr,
): Boolean {
    if (actual == expected) return true
    if (expected == TypeExpr.ANY || actual == TypeExpr.ANY) return true
    if (actual == TypeExpr.INT && expected == TypeExpr.FLOAT) return true
    if (expected is TypeExpr.Nullable) {
        if (actual == TypeExpr.NULL) return true
        return isAssignableRich(actual, expected.inner)
    }
    if (actual is TypeExpr.Nullable) return false
    if (expected is TypeExpr.Union) {
        return expected.members.any { isAssignableRich(actual, it) }
    }
    if (actual is TypeExpr.Union) {
        return actual.members.all { isAssignableRich(it, expected) }
    }
    if (actual is TypeExpr.Generic && expected is TypeExpr.Generic) {
        if (actual.name != expected.name) return false
        if (actual.arguments.size != expected.arguments.size) return false
        return actual.arguments.zip(expected.arguments).all { (a, e) -> isAssignableRich(a, e) }
    }
    if (actual is TypeExpr.Named && expected is TypeExpr.Generic) {
        // Bare List/Map fit any parameterisation of themselves.
        return actual.name == expected.name
    }
    if (actual is TypeExpr.Generic && expected is TypeExpr.Named) {
        return actual.name == expected.name
    }
    if (actual is TypeExpr.FunctionType && expected is TypeExpr.FunctionType) {
        // A suspend callable only fits a suspend slot; a plain callable fits
        // both (it simply never suspends), matching Kotlin.
        if (actual.suspend && !expected.suspend) return false
        // Brace lambdas carry an implicit `it: Any` parameter; one that
        // fits a zero-parameter slot is called with Unit for `it` by the
        // arity-lenient VM, so `suspend { ... }` fits `suspend () -> Unit`.
        if (expected.parameters.isEmpty() &&
            actual.parameters == listOf(TypeExpr.ANY)
        ) {
            return isAssignableRich(actual.returnType, expected.returnType)
        }
        if (actual.parameters.size != expected.parameters.size) return false
        val paramsOk =
            actual.parameters
                .zip(expected.parameters)
                .all { (a, e) -> isAssignableRich(e, a) } // contravariant parameters
        return paramsOk && isAssignableRich(actual.returnType, expected.returnType)
    }
    if (expected is TypeExpr.Named &&
        expected.name == "Function" &&
        actual is TypeExpr.FunctionType
    ) {
        return true
    }
    return false
}

/**
 * Unifies [pattern] (which may contain type variables) against [actual],
 * recording bindings. Returns false on a structural mismatch. Numeric
 * widening is honoured: unifying T with Int after T=Float keeps Float.
 */
@Suppress("CyclomaticComplexMethod") // exhaustive type-shape dispatch
internal fun unifyType(
    pattern: TypeExpr,
    actual: TypeExpr,
    bindings: MutableMap<String, TypeExpr>,
): Boolean =
    when (pattern) {
        is TypeExpr.Variable -> {
            val existing = bindings[pattern.name]
            when {
                // `T` against `T` (a lambda parameter typed by the
                // still-open variable) binds nothing.
                actual == pattern -> true
                // Null/Any carry no element type: `getOr(map, key, null)`
                // must not bind V = Null and poison the result type.
                actual == TypeExpr.NULL || actual == TypeExpr.ANY -> true
                existing == null -> {
                    if (pattern.name !in actual.variables()) {
                        bindings[pattern.name] = actual
                    }
                    true
                }
                // An actual still mentioning the variable (lambda
                // checked before inference closed it) must not widen
                // the binding into a union like `Enemy | T`.
                pattern.name in actual.variables() -> true
                else -> {
                    bindings[pattern.name] = TypeExpr.join(existing, actual)
                    true
                }
            }
        }
        is TypeExpr.Generic -> {
            if (actual !is TypeExpr.Generic || actual.name != pattern.name) {
                // Bare List/Map or Any: nothing to bind, not a hard mismatch.
                actual == TypeExpr.ANY || (actual is TypeExpr.Named && actual.name == pattern.name)
            } else {
                pattern.arguments.zip(actual.arguments).all { (p, a) -> unifyType(p, a, bindings) }
            }
        }
        is TypeExpr.Nullable -> {
            val inner = if (actual is TypeExpr.Nullable) actual.inner else actual
            if (inner == TypeExpr.NULL) true else unifyType(pattern.inner, inner, bindings)
        }
        is TypeExpr.Union -> pattern.members.any { unifyType(it, actual, bindings) }
        is TypeExpr.FunctionType -> {
            if (actual is TypeExpr.FunctionType && actual.suspend && !pattern.suspend) {
                false
            } else if (actual !is TypeExpr.FunctionType) {
                actual == TypeExpr.ANY
            } else {
                pattern.parameters
                    .zip(actual.parameters)
                    .all { (p, a) -> unifyType(p, a, bindings) } &&
                    unifyType(pattern.returnType, actual.returnType, bindings)
            }
        }
        is TypeExpr.Named -> true
    }

private class TypeParser(
    private val text: String,
) {
    private var pos: Int = 0

    fun atEnd(): Boolean = pos >= text.length

    fun skipSpaces() {
        while (pos < text.length && text[pos].isWhitespace()) pos++
    }

    private fun peek(): Char = if (pos < text.length) text[pos] else '\u0000'

    fun parseType(): TypeExpr? {
        val first = parsePostfix() ?: return null
        skipSpaces()
        if (peek() != '|') return first
        val members = mutableListOf(first)
        while (peek() == '|') {
            pos++
            members += parsePostfix() ?: return null
            skipSpaces()
        }
        return TypeExpr.unionOf(members)
    }

    private fun parsePostfix(): TypeExpr? {
        var type = parsePrimary() ?: return null
        skipSpaces()
        while (peek() == '?') {
            pos++
            type = TypeExpr.nullable(type)
            skipSpaces()
        }
        return type
    }

    private fun parsePrimary(): TypeExpr? {
        skipSpaces()
        if (text.startsWith("suspend", pos) &&
            (pos + 7 >= text.length || !text[pos + 7].isLetterOrDigit())
        ) {
            val save = pos
            pos += 7
            skipSpaces()
            val inner = parsePrimary()
            if (inner is TypeExpr.FunctionType) return inner.copy(suspend = true)
            pos = save
        }
        if (peek() == '(') {
            pos++
            val params = mutableListOf<TypeExpr>()
            skipSpaces()
            if (peek() != ')') {
                while (true) {
                    params += parseType() ?: return null
                    skipSpaces()
                    if (peek() == ',') {
                        pos++
                    } else {
                        break
                    }
                }
            }
            if (peek() != ')') return null
            pos++
            skipSpaces()
            if (text.startsWith("->", pos)) {
                pos += 2
                val ret = parsePostfix() ?: return null
                return TypeExpr.FunctionType(params, ret)
            }
            return if (params.size == 1) params[0] else null
        }
        val name = parseName() ?: return null
        skipSpaces()
        if (peek() == '<') {
            pos++
            val args = mutableListOf<TypeExpr>()
            while (true) {
                args += parseType() ?: return null
                skipSpaces()
                when (peek()) {
                    ',' -> pos++
                    '>' -> {
                        pos++
                        return TypeExpr.Generic(name, args)
                    }
                    else -> return null
                }
            }
        }
        return when (name) {
            "Int", "Float", "Double", "Bool", "Boolean", "String", "Unit", "Null",
            "List", "Map", "Function", "Any",
            ->
                TypeExpr.Named(
                    when (name) {
                        "Double" -> "Float"
                        "Boolean" -> "Bool"
                        else -> name
                    },
                )
            else ->
                if (name.length == 1 && name[0].isUpperCase()) {
                    TypeExpr.Variable(name)
                } else {
                    TypeExpr.Named(name)
                }
        }
    }

    private fun parseName(): String? {
        skipSpaces()
        if (pos >= text.length || !(text[pos].isLetter() || text[pos] == '_')) return null
        val start = pos
        while (pos < text.length && (text[pos].isLetterOrDigit() || text[pos] == '_')) pos++
        return text.substring(start, pos)
    }
}
