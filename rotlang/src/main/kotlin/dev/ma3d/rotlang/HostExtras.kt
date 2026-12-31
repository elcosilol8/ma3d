package dev.ma3d.rotlang

/**
 * Documentation/catalog metadata for one host function, used by LSP completion,
 * generated docs and the CLI `rot doc` command. Registration of docs is
 * separate from registration of the function so plain registries stay lean.
 */
public data class HostFunctionDoc(
    public val name: String,
    public val category: String,
    public val summary: String,
    public val signature: String,
    public val example: String = "",
)

/** A named bundle of host functions plus their docs, registered as one unit. */
public class HostModule(
    public val name: String,
) {
    private val registrations: MutableList<Pair<HostSignature, (List<RotValue>) -> RotValue>> =
        mutableListOf()
    private val docs: MutableList<HostFunctionDoc> = mutableListOf()

    public val size: Int
        get() = registrations.size

    public fun function(
        signature: HostSignature,
        doc: HostFunctionDoc? = null,
        implementation: (List<RotValue>) -> RotValue,
    ): HostModule {
        registrations += signature to implementation
        if (doc != null) docs += doc
        return this
    }

    /** Registers all functions into [registry]; returns the docs for catalogs. */
    public fun installInto(registry: HostRegistry): List<HostFunctionDoc> {
        for ((signature, implementation) in registrations) {
            registry.register(signature, implementation)
        }
        return docs.toList()
    }

    public fun signatures(): List<HostSignature> = registrations.map { it.first }

    public fun docs(): List<HostFunctionDoc> = docs.toList()
}

/** Typed registration helpers so host code avoids manual [RotValue] casting. */
public object HostDsl {
    public fun intFunction(
        registry: HostRegistry,
        name: String,
        parameterNames: List<String>,
        body: (List<Long>) -> Long,
    ) {
        registry.register(
            HostSignature(name, parameterNames.map { HostParameter(it, "Int") }, "Int"),
        ) { args -> RotValue.IntValue(body(args.map { (it as RotValue.IntValue).value })) }
    }

    public fun floatFunction(
        registry: HostRegistry,
        name: String,
        parameterNames: List<String>,
        body: (List<Double>) -> Double,
    ) {
        registry.register(
            HostSignature(name, parameterNames.map { HostParameter(it, "Float") }, "Float"),
        ) { args ->
            RotValue.FloatValue(
                body(
                    args.map {
                        when (it) {
                            is RotValue.FloatValue -> it.value
                            is RotValue.IntValue -> it.value.toDouble()
                            else -> throw IllegalArgumentException("expected a number")
                        }
                    },
                ),
            )
        }
    }

    public fun stringFunction(
        registry: HostRegistry,
        name: String,
        parameterNames: List<String>,
        body: (List<String>) -> String,
    ) {
        registry.register(
            HostSignature(name, parameterNames.map { HostParameter(it, "String") }, "String"),
        ) { args -> RotValue.StringValue(body(args.map { (it as RotValue.StringValue).value })) }
    }

    public fun boolFunction(
        registry: HostRegistry,
        name: String,
        parameterNames: List<String>,
        body: (List<Boolean>) -> Boolean,
    ) {
        registry.register(
            HostSignature(name, parameterNames.map { HostParameter(it, "Bool") }, "Bool"),
        ) { args -> RotValue.BoolValue(body(args.map { (it as RotValue.BoolValue).value })) }
    }

    public fun unitFunction(
        registry: HostRegistry,
        name: String,
        parameters: List<HostParameter>,
        body: (List<RotValue>) -> Unit,
    ) {
        registry.register(HostSignature(name, parameters, "Unit")) { args ->
            body(args)
            RotValue.UnitValue
        }
    }

    /**
     * Variadic host function: the declared signature has [maxArgs] `Any`
     * parameters, so scripts see a fixed-arity function; hosts that need true
     * variadic behaviour register one overload per supported arity under
     * distinct names. This helper instead takes a single List argument, which
     * is the Rotlang-idiomatic variadic shape: `name([a, b, c])`.
     */
    public fun listFunction(
        registry: HostRegistry,
        name: String,
        returnTypeName: String,
        body: (List<RotValue>) -> RotValue,
    ) {
        registry.register(
            HostSignature(name, listOf(HostParameter("args", "List")), returnTypeName),
        ) { args -> body((args[0] as RotValue.ListValue).values) }
    }
}

/** Renders a host signature the way docs and hover text show it: `name(a: Int) -> Int`. */
public fun HostSignature.render(): String {
    val params = parameters.joinToString(", ") { "${it.name}: ${it.typeName}" }
    return "$name($params) -> $returnTypeName"
}

/** True when [typeName] is a known Rotlang type name usable in host signatures. */
public fun isKnownTypeName(typeName: String): Boolean = typeName in KNOWN_TYPE_NAMES

public val KNOWN_TYPE_NAMES: Set<String> =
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

/**
 * Validates every signature in [registry] (known type names, identifier-shaped
 * names) and returns the list of problems; empty means the registry is clean.
 */
public fun HostRegistry.validate(): List<String> {
    val problems = mutableListOf<String>()
    val identifier = Regex("[A-Za-z_][A-Za-z0-9_]*")
    for (signature in signatures()) {
        if (!identifier.matches(signature.name)) {
            problems += "Host function name '${signature.name}' is not a valid Rotlang identifier"
        }
        for (parameter in signature.parameters) {
            if (!isKnownTypeName(parameter.typeName)) {
                problems += "Host function '${signature.name}' parameter '${parameter.name}' " +
                    "has unknown type '${parameter.typeName}'"
            }
        }
        if (!isKnownTypeName(signature.returnTypeName)) {
            problems += "Host function '${signature.name}' has unknown return type " +
                "'${signature.returnTypeName}'"
        }
    }
    return problems
}
