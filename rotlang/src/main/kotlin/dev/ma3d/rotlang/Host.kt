package dev.ma3d.rotlang

/**
 * Typed value crossing the Rotlang host boundary. The original Phase 0 set
 * (Int/Float/Bool/String/Unit/List) was extended in the Rotlang expansion with
 * Null, Map and Function values; the original variants are unchanged.
 */
public sealed interface RotValue {
    public val typeName: String

    public data class IntValue(
        public val value: Long,
    ) : RotValue {
        override val typeName: String = "Int"
    }

    public data class FloatValue(
        public val value: Double,
    ) : RotValue {
        override val typeName: String = "Float"
    }

    public data class BoolValue(
        public val value: Boolean,
    ) : RotValue {
        override val typeName: String = "Bool"
    }

    public data class StringValue(
        public val value: String,
    ) : RotValue {
        override val typeName: String = "String"
    }

    public data object UnitValue : RotValue {
        override val typeName: String = "Unit"
    }

    public data class ListValue(
        public val values: List<RotValue>,
    ) : RotValue {
        override val typeName: String = "List"
    }

    /** The absence of a value; distinct from [UnitValue] (a returned nothing). */
    public data object NullValue : RotValue {
        override val typeName: String = "Null"
    }

    /**
     * String-keyed record/map. Iteration order is insertion order; equality is
     * by content. Scripts treat maps as immutable values: update operations
     * produce a new map.
     */
    public data class MapValue(
        public val entries: Map<String, RotValue>,
    ) : RotValue {
        override val typeName: String = "Map"
    }

    /**
     * A first-class script function value: the (possibly mangled) function name
     * plus the values it captured from its defining scope, by value. Host code
     * can store and pass these around but cannot invoke them directly; only the
     * VM can, which keeps the sandbox boundary intact.
     */
    public data class FunctionValue(
        public val functionName: String,
        public val captures: List<RotValue>,
    ) : RotValue {
        override val typeName: String = "Function"
    }
}

/** Declared parameter of a host function: name plus expected [RotValue.typeName]. */
public data class HostParameter(
    public val name: String,
    public val typeName: String,
) {
    init {
        require(name.isNotBlank()) { "Host parameter name must not be blank" }
        require(typeName.isNotBlank()) { "Host parameter type must not be blank" }
    }
}

/** Signature a host function registers under; checked before every call. */
public data class HostSignature(
    public val name: String,
    public val parameters: List<HostParameter>,
    public val returnTypeName: String,
) {
    init {
        require(name.isNotBlank()) { "Host function name must not be blank" }
        require(parameters.distinctBy { it.name }.size == parameters.size) {
            "Duplicate parameter name in host function '$name'"
        }
    }
}

/** Structured host-call failure. Host calls never throw across the boundary. */
public sealed interface HostError {
    public val message: String

    public data class UnknownFunction(
        public val name: String,
    ) : HostError {
        override val message: String = "Unknown host function: $name"
    }

    public data class ArityMismatch(
        public val name: String,
        public val expected: Int,
        public val actual: Int,
    ) : HostError {
        override val message: String =
            "Host function '$name' expects $expected argument(s), got $actual"
    }

    public data class TypeMismatch(
        public val name: String,
        public val parameter: String,
        public val expected: String,
        public val actual: String,
    ) : HostError {
        override val message: String =
            "Host function '$name' parameter '$parameter' expects $expected, got $actual"
    }

    public data class ReturnTypeMismatch(
        public val name: String,
        public val expected: String,
        public val actual: String,
    ) : HostError {
        override val message: String =
            "Host function '$name' declared return $expected but returned $actual"
    }

    public data class HostThrew(
        public val name: String,
        public val cause: String,
    ) : HostError {
        override val message: String = "Host function '$name' threw: $cause"
    }
}

/** Host call outcome: a value or a structured [HostError]. */
public sealed interface HostResult {
    public data class Ok(
        public val value: RotValue,
    ) : HostResult

    public data class Err(
        public val error: HostError,
    ) : HostResult
}

/**
 * Registry of engine functions exposed to Rotlang. Registration is explicit and
 * duplicate names are rejected; calls are arity- and type-checked against the
 * declared signature before the implementation runs, and the return value is
 * checked afterwards. Implementations that throw are converted to
 * [HostError.HostThrew] so script errors stay data, not crashes.
 */
public class HostRegistry {
    private class Entry(
        val signature: HostSignature,
        val implementation: (List<RotValue>) -> RotValue,
    )

    private val entries: MutableMap<String, Entry> = mutableMapOf()

    public val size: Int
        get() = entries.size

    public fun register(
        signature: HostSignature,
        implementation: (List<RotValue>) -> RotValue,
    ) {
        require(signature.name !in entries) {
            "Host function '${signature.name}' is already registered"
        }
        entries[signature.name] = Entry(signature, implementation)
    }

    public fun isRegistered(name: String): Boolean = name in entries

    /** Removes a registration; returns true when one existed. Hot-reload tooling uses this. */
    public fun unregister(name: String): Boolean = entries.remove(name) != null

    /** All signatures, sorted by name, for tooling/catalog generation. */
    public fun signatures(): List<HostSignature> = entries.values.map { it.signature }.sortedBy { it.name }

    /** Deep-copies registrations into a new registry (implementations are shared). */
    public fun snapshot(): HostRegistry {
        val copy = HostRegistry()
        for ((name, entry) in entries) copy.entries[name] = entry
        return copy
    }

    /** Registers every function of [other] that is not already present; returns the names added. */
    public fun mergeFrom(other: HostRegistry): List<String> {
        val added = mutableListOf<String>()
        for ((name, entry) in other.entries) {
            if (name !in entries) {
                entries[name] = entry
                added += name
            }
        }
        return added.sorted()
    }

    public fun signature(name: String): HostSignature? = entries[name]?.signature

    /** Registered names, sorted, for deterministic tooling output. */
    public fun names(): List<String> = entries.keys.sorted()

    public fun call(
        name: String,
        arguments: List<RotValue>,
    ): HostResult {
        val entry =
            entries[name]
                ?: return HostResult.Err(HostError.UnknownFunction(name))
        val signature = entry.signature
        if (arguments.size != signature.parameters.size) {
            return HostResult.Err(
                HostError.ArityMismatch(name, signature.parameters.size, arguments.size),
            )
        }
        val coerced =
            arguments.mapIndexed { index, argument ->
                coerceRotValue(signature.parameters[index].typeName, argument)
            }
        for ((parameter, argument) in signature.parameters.zip(coerced)) {
            if (!typeMatches(parameter.typeName, argument)) {
                return HostResult.Err(
                    HostError.TypeMismatch(
                        name = name,
                        parameter = parameter.name,
                        expected = parameter.typeName,
                        actual = argument.typeName,
                    ),
                )
            }
        }
        val value =
            try {
                entry.implementation(coerced)
            } catch (e: Exception) {
                return HostResult.Err(HostError.HostThrew(name, e.message ?: e::class.simpleName ?: "error"))
            }
        if (!typeMatches(signature.returnTypeName, value)) {
            return HostResult.Err(
                HostError.ReturnTypeMismatch(name, signature.returnTypeName, value.typeName),
            )
        }
        return HostResult.Ok(value)
    }

    private fun typeMatches(
        expected: String,
        value: RotValue,
    ): Boolean = rotTypeMatches(expected, value)
}

/**
 * True when [value] fits the declared type name [expected], using
 * the same type grammar scripts write: `Int`, `Float` (accepts Int,
 * the host-boundary widening rule), `String?` (nullable), unions
 * (`Int | String`), parameterised containers (`List<Int>`,
 * `Map<String, Float>`, checked element-wise), function types
 * (`(Int) -> Bool`, any script function), and declared type names
 * (a tagged map whose `type` is the name, an `object:` singleton of
 * it, or a variant whose `$super` is the name). Unknown names only
 * match that exact tag, so a typo'd signature fails calls loudly
 * instead of accepting everything.
 */
public fun rotTypeMatches(
    expected: String,
    value: RotValue,
): Boolean {
    val type = expected.trim()
    val union = splitTopLevel(type, '|')
    if (union.size > 1) return union.any { rotTypeMatches(it, value) }
    if (type.endsWith("?")) {
        return value == RotValue.NullValue ||
            rotTypeMatches(type.dropLast(1), value)
    }
    if (type == "Any") return true
    if (type == "Float" && value is RotValue.IntValue) return true
    if (type.startsWith("(") && type.contains("->")) {
        return value is RotValue.FunctionValue
    }
    val generic = Regex("""^([A-Za-z_][A-Za-z0-9_]*)<(.+)>$""").matchEntire(type)
    if (generic != null) {
        val name = generic.groupValues[1]
        val arguments = splitTopLevel(generic.groupValues[2], ',')
        return when (name) {
            "List" ->
                value is RotValue.ListValue &&
                    arguments.size == 1 &&
                    value.values.all { rotTypeMatches(arguments[0], it) }
            "Map" ->
                value is RotValue.MapValue &&
                    arguments.size == 2 &&
                    value.entries.values.all { rotTypeMatches(arguments[1], it) }
            else -> false
        }
    }
    if (type == value.typeName) return true
    if (value is RotValue.MapValue) {
        val tag = (value.entries["type"] as? RotValue.StringValue)?.value
        val supertype = (value.entries["\$super"] as? RotValue.StringValue)?.value
        return tag == type || tag == "object:$type" || supertype == type
    }
    return false
}

/**
 * Applies the host-boundary widening coercion for [expected]:
 * Int becomes Float wherever the declared type says Float,
 * including inside `List<Float>`, `Map<String, Float>`, nullable
 * and union types (the first union member that matches decides).
 * Values that do not fit are returned unchanged; [rotTypeMatches]
 * reports them.
 */
public fun coerceRotValue(
    expected: String,
    value: RotValue,
): RotValue {
    val type = expected.trim()
    val union = splitTopLevel(type, '|')
    if (union.size > 1) {
        val member =
            union.firstOrNull { rotTypeMatches(it, value) } ?: return value
        return coerceRotValue(member, value)
    }
    if (type.endsWith("?")) {
        return if (value == RotValue.NullValue) {
            value
        } else {
            coerceRotValue(type.dropLast(1), value)
        }
    }
    if (type == "Float" && value is RotValue.IntValue) {
        return RotValue.FloatValue(value.value.toDouble())
    }
    val generic = Regex("""^([A-Za-z_][A-Za-z0-9_]*)<(.+)>$""").matchEntire(type)
    if (generic != null) {
        val arguments = splitTopLevel(generic.groupValues[2], ',')
        return when (generic.groupValues[1]) {
            "List" ->
                if (value is RotValue.ListValue && arguments.size == 1) {
                    RotValue.ListValue(
                        value.values.map { coerceRotValue(arguments[0], it) },
                    )
                } else {
                    value
                }
            "Map" ->
                if (value is RotValue.MapValue && arguments.size == 2) {
                    RotValue.MapValue(
                        value.entries.mapValues { (_, entry) ->
                            coerceRotValue(arguments[1], entry)
                        },
                    )
                } else {
                    value
                }
            else -> value
        }
    }
    return value
}

/** Splits [text] on [separator] occurrences outside any `<...>` nesting. */
private fun splitTopLevel(
    text: String,
    separator: Char,
): List<String> {
    val parts = mutableListOf<String>()
    var depth = 0
    var start = 0
    for (index in text.indices) {
        when (text[index]) {
            '<' -> depth++
            '>' -> depth--
            separator ->
                if (depth == 0) {
                    parts += text.substring(start, index).trim()
                    start = index + 1
                }
        }
    }
    parts += text.substring(start).trim()
    return parts
}
