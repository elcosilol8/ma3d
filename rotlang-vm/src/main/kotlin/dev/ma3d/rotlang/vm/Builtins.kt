package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.RotRegex
import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.RotValues
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.cosh
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sinh
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.math.tanh
import kotlin.math.truncate

/**
 * Builtin functions of the Rotlang core library. Ordinal is the bytecode
 * operand, so entries are only ever appended. Higher-order builtins
 * (map/filter/reduce/...) receive a [RotValue.FunctionValue] and are executed
 * by the VM itself, which can invoke closures; the rest run in
 * [executeBuiltin].
 */
public enum class Builtin {
    PRINT,
    LOG,
    ABS,
    MIN,
    MAX,
    CLAMP,
    SQRT,
    FLOOR,
    CEIL,
    LEN,
    STR,
    INT,
    FLOAT,
    PUSH,
    TYPE_OF,
    HASH_CODE,
    ASSERT,
    ERROR,
    RANGE,
    SIN,
    COS,
    TAN,
    ASIN,
    ACOS,
    ATAN,
    ATAN2,
    SINH,
    COSH,
    TANH,
    EXP,
    LOG_NAT,
    LOG2,
    LOG10,
    POW_FN,
    SIGN,
    ROUND,
    TRUNC,
    FRACT,
    HYPOT,
    DEG_TO_RAD,
    RAD_TO_DEG,
    IS_NAN,
    IS_INFINITE,
    LERP,
    UPPER,
    LOWER,
    TRIM,
    TRIM_START,
    TRIM_END,
    STARTS_WITH,
    ENDS_WITH,
    CONTAINS,
    INDEX_OF,
    LAST_INDEX_OF,
    SUBSTRING,
    REPLACE,
    SPLIT,
    JOIN,
    REPEAT,
    PAD_START,
    PAD_END,
    CHAR_AT,
    CODE_POINT,
    FROM_CODE_POINT,
    REVERSE,
    FIRST,
    LAST,
    REST,
    TAKE,
    DROP,
    SLICE,
    SORT,
    SUM,
    PRODUCT,
    ZIP,
    ENUMERATE,
    FLATTEN,
    UNIQUE,
    COUNT_OF,
    KEYS,
    VALUES,
    ENTRIES,
    HAS_KEY,
    GET_OR,
    MAP_PUT,
    MAP_REMOVE,
    IS_EMPTY_FN,
    BOOL_FN,
    PARSE_INT,
    PARSE_FLOAT,
    MAP_FN,
    FILTER,
    REDUCE,
    ANY_FN,
    ALL_FN,
    FIND,
    FIND_INDEX,
    SORT_BY,
    COUNT_WHERE,
    FOR_EACH,
    APPLY,
    COMPOSE,
    IDENTITY,
    CONSTANT_FN,
    JSON_PARSE,
    JSON_STRINGIFY,
    REGEX_MATCH,
    REGEX_FIND,
    REGEX_REPLACE,
}

/** Static signature of a builtin, used by the checker and LSP completion. */
public data class BuiltinSignature(
    public val builtin: Builtin,
    public val name: String,
    public val parameterTypes: List<TypeExpr>,
    public val returnType: TypeExpr,
    public val minArgs: Int = parameterTypes.size,
    public val category: String = "core",
    public val summary: String = "",
) {
    public val maxArgs: Int
        get() = parameterTypes.size

    /**
     * Declared parameter names, parallel to [parameterTypes]. Named
     * arguments on builtin calls resolve against these names, exactly as
     * on user and host functions (see [BuiltinParameterNames]).
     */
    public val parameterNames: List<String>
        get() = BuiltinParameterNames.of(name)

    /** Erased parameter types, for callers that only need [RotType]. */
    public val erasedParameterTypes: List<RotType>
        get() = parameterTypes.map { it.erased() }

    public fun render(): String {
        val names = parameterNames
        val params =
            parameterTypes
                .mapIndexed { index, type ->
                    val paramName = names.getOrNull(index)
                    if (paramName != null) "$paramName: ${type.render()}" else type.render()
                }.joinToString(", ")
        return "$name($params) -> ${returnType.render()}"
    }
}

private fun t(name: String): TypeExpr = TypeExpr.Named(name)

private fun v(name: String): TypeExpr = TypeExpr.Variable(name)

private fun listType(element: TypeExpr): TypeExpr = TypeExpr.listOf(element)

private fun mapType(value: TypeExpr): TypeExpr = TypeExpr.mapOf(value)

private fun fnOf(
    params: List<TypeExpr>,
    ret: TypeExpr,
): TypeExpr = TypeExpr.FunctionType(params, ret)

private val ANY: TypeExpr = TypeExpr.ANY
private val INT: TypeExpr = TypeExpr.INT
private val FLOAT: TypeExpr = TypeExpr.FLOAT
private val BOOL: TypeExpr = TypeExpr.BOOL
private val STRING: TypeExpr = TypeExpr.STRING
private val UNIT: TypeExpr = TypeExpr.UNIT

/** The builtin table. User functions shadow host functions, which shadow builtins. */
public object Builtins {
    public val signatures: List<BuiltinSignature> =
        listOf(
            BuiltinSignature(Builtin.PRINT, "print", listOf(ANY), UNIT, category = "io", summary = "Append a line to script output"),
            BuiltinSignature(Builtin.LOG, "log", listOf(ANY), UNIT, category = "io", summary = "Append a line to script output"),
            BuiltinSignature(
                Builtin.ABS,
                "abs",
                listOf(v("T")),
                v("T"),
                category = "math",
                summary = "Absolute value, keeping Int/Float flavour",
            ),
            BuiltinSignature(
                Builtin.MIN,
                "min",
                listOf(v("T"), v("T")),
                v("T"),
                category = "math",
                summary = "Smaller of two numbers; Int+Int is Int, any Float widens to Float",
            ),
            BuiltinSignature(
                Builtin.MAX,
                "max",
                listOf(v("T"), v("T")),
                v("T"),
                category = "math",
                summary = "Larger of two numbers; Int+Int is Int, any Float widens to Float",
            ),
            BuiltinSignature(
                Builtin.CLAMP,
                "clamp",
                listOf(v("T"), v("T"), v("T")),
                v("T"),
                category = "math",
                summary = "Clamp value into [low, high], keeping Int/Float flavour",
            ),
            BuiltinSignature(Builtin.SQRT, "sqrt", listOf(FLOAT), FLOAT, category = "math", summary = "Square root"),
            BuiltinSignature(Builtin.FLOOR, "floor", listOf(FLOAT), INT, category = "math", summary = "Round toward negative infinity"),
            BuiltinSignature(Builtin.CEIL, "ceil", listOf(FLOAT), INT, category = "math", summary = "Round toward positive infinity"),
            BuiltinSignature(Builtin.LEN, "len", listOf(ANY), INT, category = "core", summary = "Length of a string, list or map"),
            BuiltinSignature(Builtin.STR, "str", listOf(ANY), STRING, category = "core", summary = "Canonical string form"),
            BuiltinSignature(Builtin.INT, "int", listOf(ANY), INT, category = "core", summary = "Convert to Int"),
            BuiltinSignature(Builtin.FLOAT, "float", listOf(ANY), FLOAT, category = "core", summary = "Convert to Float"),
            BuiltinSignature(
                Builtin.PUSH,
                "push",
                listOf(listType(v("T")), v("T")),
                listType(v("T")),
                category = "list",
                summary = "New list with an element appended",
            ),
            BuiltinSignature(Builtin.TYPE_OF, "typeOf", listOf(ANY), STRING, category = "core", summary = "Runtime type name"),
            BuiltinSignature(
                Builtin.HASH_CODE,
                "hashCode",
                listOf(ANY),
                INT,
                category = "core",
                summary = "Stable structural hash (data class hashCode)",
            ),
            BuiltinSignature(
                Builtin.ASSERT,
                "assert",
                listOf(BOOL, STRING),
                UNIT,
                minArgs = 1,
                category = "core",
                summary = "Throw when the condition is false",
            ),
            BuiltinSignature(Builtin.ERROR, "error", listOf(ANY), ANY, category = "core", summary = "Throw a value as an error"),
            BuiltinSignature(
                Builtin.RANGE,
                "range",
                listOf(INT, INT, INT),
                listType(INT),
                minArgs = 1,
                category = "list",
                summary = "Integer range list: range(end), range(start, end[, step])",
            ),
            BuiltinSignature(Builtin.SIN, "sin", listOf(FLOAT), FLOAT, category = "math", summary = "Sine (radians)"),
            BuiltinSignature(Builtin.COS, "cos", listOf(FLOAT), FLOAT, category = "math", summary = "Cosine (radians)"),
            BuiltinSignature(Builtin.TAN, "tan", listOf(FLOAT), FLOAT, category = "math", summary = "Tangent (radians)"),
            BuiltinSignature(Builtin.ASIN, "asin", listOf(FLOAT), FLOAT, category = "math", summary = "Arc sine"),
            BuiltinSignature(Builtin.ACOS, "acos", listOf(FLOAT), FLOAT, category = "math", summary = "Arc cosine"),
            BuiltinSignature(Builtin.ATAN, "atan", listOf(FLOAT), FLOAT, category = "math", summary = "Arc tangent"),
            BuiltinSignature(Builtin.ATAN2, "atan2", listOf(FLOAT, FLOAT), FLOAT, category = "math", summary = "Arc tangent of y/x"),
            BuiltinSignature(Builtin.SINH, "sinh", listOf(FLOAT), FLOAT, category = "math", summary = "Hyperbolic sine"),
            BuiltinSignature(Builtin.COSH, "cosh", listOf(FLOAT), FLOAT, category = "math", summary = "Hyperbolic cosine"),
            BuiltinSignature(Builtin.TANH, "tanh", listOf(FLOAT), FLOAT, category = "math", summary = "Hyperbolic tangent"),
            BuiltinSignature(Builtin.EXP, "exp", listOf(FLOAT), FLOAT, category = "math", summary = "e raised to a power"),
            BuiltinSignature(Builtin.LOG_NAT, "ln", listOf(FLOAT), FLOAT, category = "math", summary = "Natural logarithm"),
            BuiltinSignature(Builtin.LOG2, "log2", listOf(FLOAT), FLOAT, category = "math", summary = "Base-2 logarithm"),
            BuiltinSignature(Builtin.LOG10, "log10", listOf(FLOAT), FLOAT, category = "math", summary = "Base-10 logarithm"),
            BuiltinSignature(Builtin.POW_FN, "pow", listOf(FLOAT, FLOAT), FLOAT, category = "math", summary = "Float power"),
            BuiltinSignature(Builtin.SIGN, "sign", listOf(FLOAT), INT, category = "math", summary = "-1, 0 or 1"),
            BuiltinSignature(Builtin.ROUND, "round", listOf(FLOAT), INT, category = "math", summary = "Round to nearest Int"),
            BuiltinSignature(Builtin.TRUNC, "trunc", listOf(FLOAT), INT, category = "math", summary = "Truncate toward zero"),
            BuiltinSignature(Builtin.FRACT, "fract", listOf(FLOAT), FLOAT, category = "math", summary = "Fractional part"),
            BuiltinSignature(
                Builtin.HYPOT,
                "hypot",
                listOf(FLOAT, FLOAT),
                FLOAT,
                category = "math",
                summary = "sqrt(x*x + y*y) without overflow",
            ),
            BuiltinSignature(Builtin.DEG_TO_RAD, "degToRad", listOf(FLOAT), FLOAT, category = "math", summary = "Degrees to radians"),
            BuiltinSignature(Builtin.RAD_TO_DEG, "radToDeg", listOf(FLOAT), FLOAT, category = "math", summary = "Radians to degrees"),
            BuiltinSignature(Builtin.IS_NAN, "isNaN", listOf(FLOAT), BOOL, category = "math", summary = "True for NaN"),
            BuiltinSignature(Builtin.IS_INFINITE, "isInfinite", listOf(FLOAT), BOOL, category = "math", summary = "True for infinities"),
            BuiltinSignature(Builtin.LERP, "lerp", listOf(FLOAT, FLOAT, FLOAT), FLOAT, category = "math", summary = "Linear interpolation"),
            BuiltinSignature(Builtin.UPPER, "upper", listOf(STRING), STRING, category = "string", summary = "Uppercase"),
            BuiltinSignature(Builtin.LOWER, "lower", listOf(STRING), STRING, category = "string", summary = "Lowercase"),
            BuiltinSignature(Builtin.TRIM, "trim", listOf(STRING), STRING, category = "string", summary = "Trim whitespace"),
            BuiltinSignature(
                Builtin.TRIM_START,
                "trimStart",
                listOf(STRING),
                STRING,
                category = "string",
                summary = "Trim leading whitespace",
            ),
            BuiltinSignature(
                Builtin.TRIM_END,
                "trimEnd",
                listOf(STRING),
                STRING,
                category = "string",
                summary = "Trim trailing whitespace",
            ),
            BuiltinSignature(Builtin.STARTS_WITH, "startsWith", listOf(STRING, STRING), BOOL, category = "string", summary = "Prefix test"),
            BuiltinSignature(Builtin.ENDS_WITH, "endsWith", listOf(STRING, STRING), BOOL, category = "string", summary = "Suffix test"),
            BuiltinSignature(
                Builtin.CONTAINS,
                "contains",
                listOf(ANY, ANY),
                BOOL,
                category = "core",
                summary = "Substring / element / key membership",
            ),
            BuiltinSignature(Builtin.INDEX_OF, "indexOf", listOf(ANY, ANY), INT, category = "core", summary = "First index or -1"),
            BuiltinSignature(Builtin.LAST_INDEX_OF, "lastIndexOf", listOf(ANY, ANY), INT, category = "core", summary = "Last index or -1"),
            BuiltinSignature(
                Builtin.SUBSTRING,
                "substring",
                listOf(STRING, INT, INT),
                STRING,
                minArgs = 2,
                category = "string",
                summary = "Substring by start and optional end",
            ),
            BuiltinSignature(
                Builtin.REPLACE,
                "replace",
                listOf(STRING, STRING, STRING),
                STRING,
                category = "string",
                summary = "Replace all occurrences",
            ),
            BuiltinSignature(
                Builtin.SPLIT,
                "split",
                listOf(STRING, STRING),
                listType(STRING),
                category = "string",
                summary = "Split by separator",
            ),
            BuiltinSignature(
                Builtin.JOIN,
                "join",
                listOf(listType(ANY), STRING),
                STRING,
                minArgs = 1,
                category = "string",
                summary = "Join elements with separator",
            ),
            BuiltinSignature(Builtin.REPEAT, "repeat", listOf(STRING, INT), STRING, category = "string", summary = "Repeat a string"),
            BuiltinSignature(
                Builtin.PAD_START,
                "padStart",
                listOf(STRING, INT, STRING),
                STRING,
                minArgs = 2,
                category = "string",
                summary = "Pad to width on the left",
            ),
            BuiltinSignature(
                Builtin.PAD_END,
                "padEnd",
                listOf(STRING, INT, STRING),
                STRING,
                minArgs = 2,
                category = "string",
                summary = "Pad to width on the right",
            ),
            BuiltinSignature(
                Builtin.CHAR_AT,
                "charAt",
                listOf(STRING, INT),
                STRING,
                category = "string",
                summary = "Character at index as string",
            ),
            BuiltinSignature(
                Builtin.CODE_POINT,
                "codePoint",
                listOf(STRING),
                INT,
                category = "string",
                summary = "Code point of first character",
            ),
            BuiltinSignature(
                Builtin.FROM_CODE_POINT,
                "fromCodePoint",
                listOf(INT),
                STRING,
                category = "string",
                summary = "Character from code point",
            ),
            BuiltinSignature(
                Builtin.REVERSE,
                "reverse",
                listOf(v("T")),
                v("T"),
                category = "core",
                summary = "Reverse a list or string, keeping its type",
            ),
            BuiltinSignature(
                Builtin.FIRST,
                "first",
                listOf(listType(v("T"))),
                TypeExpr.nullable(v("T")),
                category = "list",
                summary = "First element or null",
            ),
            BuiltinSignature(
                Builtin.LAST,
                "last",
                listOf(listType(v("T"))),
                TypeExpr.nullable(v("T")),
                category = "list",
                summary = "Last element or null",
            ),
            BuiltinSignature(
                Builtin.REST,
                "rest",
                listOf(listType(v("T"))),
                listType(v("T")),
                category = "list",
                summary = "All but the first element",
            ),
            BuiltinSignature(
                Builtin.TAKE,
                "take",
                listOf(listType(v("T")), INT),
                listType(v("T")),
                category = "list",
                summary = "First n elements",
            ),
            BuiltinSignature(
                Builtin.DROP,
                "drop",
                listOf(listType(v("T")), INT),
                listType(v("T")),
                category = "list",
                summary = "Drop first n elements",
            ),
            BuiltinSignature(
                Builtin.SLICE,
                "slice",
                listOf(listType(v("T")), INT, INT),
                listType(v("T")),
                minArgs = 2,
                category = "list",
                summary = "Sublist by start and optional end",
            ),
            BuiltinSignature(
                Builtin.SORT,
                "sort",
                listOf(listType(v("T"))),
                listType(v("T")),
                category = "list",
                summary = "Sorted copy (natural order)",
            ),
            BuiltinSignature(
                Builtin.SUM,
                "sum",
                listOf(listType(v("T"))),
                v("T"),
                category = "list",
                summary = "Sum of numbers, keeping Int/Float flavour",
            ),
            BuiltinSignature(
                Builtin.PRODUCT,
                "product",
                listOf(listType(v("T"))),
                v("T"),
                category = "list",
                summary = "Product of numbers, keeping Int/Float flavour",
            ),
            BuiltinSignature(
                Builtin.ZIP,
                "zip",
                listOf(listType(v("T")), listType(v("U"))),
                listType(listType(ANY)),
                category = "list",
                summary = "Pairs of elements",
            ),
            BuiltinSignature(
                Builtin.ENUMERATE,
                "enumerate",
                listOf(listType(v("T"))),
                listType(listType(ANY)),
                category = "list",
                summary = "[index, element] pairs",
            ),
            BuiltinSignature(
                Builtin.FLATTEN,
                "flatten",
                listOf(listType(listType(v("T")))),
                listType(v("T")),
                category = "list",
                summary = "Flatten one level",
            ),
            BuiltinSignature(
                Builtin.UNIQUE,
                "unique",
                listOf(listType(v("T"))),
                listType(v("T")),
                category = "list",
                summary = "Deduplicate, keeping order",
            ),
            BuiltinSignature(
                Builtin.COUNT_OF,
                "countOf",
                listOf(listType(v("T")), v("T")),
                INT,
                category = "list",
                summary = "Occurrences of a value",
            ),
            BuiltinSignature(
                Builtin.KEYS,
                "keys",
                listOf(mapType(v("V"))),
                listType(STRING),
                category = "map",
                summary = "Map keys in insertion order",
            ),
            BuiltinSignature(
                Builtin.VALUES,
                "values",
                listOf(mapType(v("V"))),
                listType(v("V")),
                category = "map",
                summary = "Map values in insertion order",
            ),
            BuiltinSignature(
                Builtin.ENTRIES,
                "entries",
                listOf(mapType(v("V"))),
                listType(listType(ANY)),
                category = "map",
                summary = "[key, value] pairs",
            ),
            BuiltinSignature(Builtin.HAS_KEY, "hasKey", listOf(mapType(ANY), STRING), BOOL, category = "map", summary = "Key membership"),
            BuiltinSignature(
                Builtin.GET_OR,
                "getOr",
                listOf(mapType(v("V")), STRING, v("V")),
                v("V"),
                category = "map",
                summary = "Value or fallback",
            ),
            BuiltinSignature(
                Builtin.MAP_PUT,
                "mapPut",
                listOf(mapType(v("V")), STRING, v("V")),
                mapType(v("V")),
                category = "map",
                summary = "New map with key set",
            ),
            BuiltinSignature(
                Builtin.MAP_REMOVE,
                "mapRemove",
                listOf(mapType(v("V")), STRING),
                mapType(v("V")),
                category = "map",
                summary = "New map without key",
            ),
            BuiltinSignature(Builtin.IS_EMPTY_FN, "isEmpty", listOf(ANY), BOOL, category = "core", summary = "Empty string/list/map"),
            BuiltinSignature(
                Builtin.BOOL_FN,
                "bool",
                listOf(ANY),
                BOOL,
                category = "core",
                summary = "Convert to Bool (false/null are false)",
            ),
            BuiltinSignature(
                Builtin.PARSE_INT,
                "parseInt",
                listOf(STRING),
                TypeExpr.nullable(INT),
                category = "core",
                summary = "Parse Int or null",
            ),
            BuiltinSignature(
                Builtin.PARSE_FLOAT,
                "parseFloat",
                listOf(STRING),
                TypeExpr.nullable(FLOAT),
                category = "core",
                summary = "Parse Float or null",
            ),
            BuiltinSignature(
                Builtin.MAP_FN,
                "map",
                listOf(listType(v("T")), fnOf(listOf(v("T")), v("U"))),
                listType(v("U")),
                category = "list",
                summary = "Transform each element",
            ),
            BuiltinSignature(
                Builtin.FILTER,
                "filter",
                listOf(listType(v("T")), fnOf(listOf(v("T")), BOOL)),
                listType(v("T")),
                category = "list",
                summary = "Keep elements passing the predicate",
            ),
            BuiltinSignature(
                Builtin.REDUCE,
                "reduce",
                listOf(listType(v("T")), v("U"), fnOf(listOf(v("U"), v("T")), v("U"))),
                v("U"),
                category = "list",
                summary = "Fold with an initial value",
            ),
            BuiltinSignature(
                Builtin.ANY_FN,
                "any",
                listOf(listType(v("T")), fnOf(listOf(v("T")), BOOL)),
                BOOL,
                category = "list",
                summary = "Any element passes",
            ),
            BuiltinSignature(
                Builtin.ALL_FN,
                "all",
                listOf(listType(v("T")), fnOf(listOf(v("T")), BOOL)),
                BOOL,
                category = "list",
                summary = "All elements pass",
            ),
            BuiltinSignature(
                Builtin.FIND,
                "find",
                listOf(listType(v("T")), fnOf(listOf(v("T")), BOOL)),
                TypeExpr.nullable(v("T")),
                category = "list",
                summary = "First matching element or null",
            ),
            BuiltinSignature(
                Builtin.FIND_INDEX,
                "findIndex",
                listOf(listType(v("T")), fnOf(listOf(v("T")), BOOL)),
                INT,
                category = "list",
                summary = "Index of first match or -1",
            ),
            BuiltinSignature(
                Builtin.SORT_BY,
                "sortBy",
                listOf(listType(v("T")), fnOf(listOf(v("T")), ANY)),
                listType(v("T")),
                category = "list",
                summary = "Sort by a key function",
            ),
            BuiltinSignature(
                Builtin.COUNT_WHERE,
                "countWhere",
                listOf(listType(v("T")), fnOf(listOf(v("T")), BOOL)),
                INT,
                category = "list",
                summary = "Count matching elements",
            ),
            BuiltinSignature(
                Builtin.FOR_EACH,
                "forEach",
                listOf(listType(v("T")), fnOf(listOf(v("T")), ANY)),
                UNIT,
                category = "list",
                summary = "Run a function for each element",
            ),
            BuiltinSignature(
                Builtin.APPLY,
                "apply",
                listOf(t("Function"), listType(ANY)),
                ANY,
                category = "core",
                summary = "Call a function value with an argument list",
            ),
            BuiltinSignature(
                Builtin.JSON_PARSE,
                "jsonParse",
                listOf(STRING),
                ANY,
                category = "json",
                summary = "Parse JSON into Rotlang values",
            ),
            BuiltinSignature(
                Builtin.JSON_STRINGIFY,
                "jsonStringify",
                listOf(ANY),
                STRING,
                category = "json",
                summary = "Serialise a value as JSON",
            ),
            BuiltinSignature(
                Builtin.REGEX_MATCH,
                "regexMatch",
                listOf(STRING, STRING),
                BOOL,
                category = "regex",
                summary = "Whole-string regex match",
            ),
            BuiltinSignature(
                Builtin.REGEX_FIND,
                "regexFind",
                listOf(STRING, STRING),
                TypeExpr.nullable(STRING),
                category = "regex",
                summary = "First regex match or null",
            ),
            BuiltinSignature(
                Builtin.REGEX_REPLACE,
                "regexReplace",
                listOf(STRING, STRING, STRING),
                STRING,
                category = "regex",
                summary = "Replace regex matches",
            ),
            BuiltinSignature(
                Builtin.COMPOSE,
                "compose",
                listOf(fnOf(listOf(v("U")), v("R")), fnOf(listOf(v("T")), v("U"))),
                fnOf(listOf(v("T")), v("R")),
                category = "core",
                summary = "compose(f, g)(x) == f(g(x))",
            ),
            BuiltinSignature(
                Builtin.IDENTITY,
                "identity",
                listOf(v("T")),
                v("T"),
                category = "core",
                summary = "Returns its argument",
            ),
            BuiltinSignature(
                Builtin.CONSTANT_FN,
                "constantFn",
                listOf(v("T")),
                fnOf(listOf(ANY), v("T")),
                category = "core",
                summary = "A function that always returns the given value",
            ),
        )

    private val byName: Map<String, BuiltinSignature> = signatures.associateBy { it.name }

    public fun signature(name: String): BuiltinSignature? = byName[name]

    /** True for builtins the VM executes itself because they invoke closures. */
    public fun isHigherOrder(builtin: Builtin): Boolean = builtin in HIGHER_ORDER

    private val HIGHER_ORDER: Set<Builtin> =
        setOf(
            Builtin.MAP_FN,
            Builtin.FILTER,
            Builtin.REDUCE,
            Builtin.ANY_FN,
            Builtin.ALL_FN,
            Builtin.FIND,
            Builtin.FIND_INDEX,
            Builtin.SORT_BY,
            Builtin.COUNT_WHERE,
            Builtin.FOR_EACH,
            Builtin.APPLY,
            Builtin.COMPOSE,
            Builtin.CONSTANT_FN,
        )

    /**
     * Checker-side result type of a builtin call given argument types, with
     * generic inference. Numeric builtins keep the operand flavour.
     */
    @Suppress("CyclomaticComplexMethod") // exhaustive builtin flavour dispatch
    internal fun resultType(
        signature: BuiltinSignature,
        argumentTypes: List<TypeExpr>,
        expectedType: TypeExpr? = null,
    ): TypeExpr {
        when (signature.builtin) {
            Builtin.ABS -> {
                val arg = argumentTypes.firstOrNull() ?: ANY
                return if (arg == INT || arg == FLOAT) arg else ANY
            }
            Builtin.MIN, Builtin.MAX -> {
                val a = argumentTypes.getOrElse(0) { ANY }
                val b = argumentTypes.getOrElse(1) { ANY }
                return when {
                    a == FLOAT || b == FLOAT -> FLOAT
                    a == INT && b == INT -> INT
                    else -> ANY
                }
            }
            Builtin.CLAMP -> {
                val types = argumentTypes.take(3)
                return when {
                    types.any { it == FLOAT } -> FLOAT
                    types.size == 3 && types.all { it == INT } -> INT
                    else -> ANY
                }
            }
            Builtin.SUM, Builtin.PRODUCT -> {
                val list = argumentTypes.firstOrNull()
                val element = (list as? TypeExpr.Generic)?.arguments?.firstOrNull() ?: ANY
                return if (element == INT || element == FLOAT) element else ANY
            }
            Builtin.REVERSE -> {
                val arg = argumentTypes.firstOrNull() ?: ANY
                return if (arg == STRING ||
                    (arg is TypeExpr.Generic && arg.name == "List")
                ) {
                    arg
                } else {
                    ANY
                }
            }
            else -> Unit
        }
        val bindings = mutableMapOf<String, TypeExpr>()
        // Bidirectional inference: an expected type binds type
        // variables the arguments leave open (`val xs: List<Int> =
        // first(...)` style slots, `identity` in a typed position).
        if (expectedType != null && expectedType != ANY) {
            unifyType(signature.returnType, expectedType, bindings)
        }
        signature.parameterTypes.zip(argumentTypes).forEach { (param, arg) ->
            unifyType(param, arg, bindings)
        }
        val result = signature.returnType.substitute(bindings)
        return if (result is TypeExpr.Variable) ANY else result
    }

    /** Checker-side argument validation beyond plain assignability. */
    @Suppress("CyclomaticComplexMethod") // exhaustive builtin argument dispatch
    internal fun argumentError(
        signature: BuiltinSignature,
        argumentTypes: List<TypeExpr>,
    ): String? {
        val numericBuiltins =
            setOf(
                Builtin.ABS,
                Builtin.MIN,
                Builtin.MAX,
                Builtin.CLAMP,
                Builtin.SQRT,
                Builtin.FLOOR,
                Builtin.CEIL,
                Builtin.SIGN,
            )
        if (signature.builtin in numericBuiltins) {
            val bad =
                argumentTypes.firstOrNull {
                    it != ANY && it != INT && it != FLOAT && it !is TypeExpr.Variable
                }
            if (bad != null) return "expects numeric arguments, got ${bad.render()}"
        }
        if (signature.builtin == Builtin.REVERSE) {
            val type = argumentTypes.firstOrNull() ?: ANY
            val ok =
                type == ANY ||
                    type is TypeExpr.Variable ||
                    type == STRING ||
                    (type is TypeExpr.Generic && type.name == "List") ||
                    type == t("List")
            if (!ok) return "expects a String or List, got ${type.render()}"
        }
        if (signature.builtin == Builtin.SUM || signature.builtin == Builtin.PRODUCT) {
            val list = argumentTypes.firstOrNull()
            val element = (list as? TypeExpr.Generic)?.arguments?.firstOrNull()
            if (element != null &&
                element != ANY &&
                element != INT &&
                element != FLOAT &&
                element !is TypeExpr.Variable
            ) {
                return "expects a List of numbers, got ${list.render()}"
            }
        }
        if (signature.builtin == Builtin.CONTAINS ||
            signature.builtin == Builtin.INDEX_OF ||
            signature.builtin == Builtin.LAST_INDEX_OF
        ) {
            val type = argumentTypes.firstOrNull() ?: ANY
            val ok =
                type == ANY ||
                    type is TypeExpr.Variable ||
                    type == STRING ||
                    (type is TypeExpr.Generic && (type.name == "List" || type.name == "Map")) ||
                    type == t("List") ||
                    type == t("Map")
            if (!ok) return "expects a String, List or Map, got ${type.render()}"
        }
        if (signature.builtin == Builtin.LEN || signature.builtin == Builtin.IS_EMPTY_FN) {
            val type = argumentTypes.firstOrNull() ?: ANY
            val ok =
                type == ANY ||
                    type is TypeExpr.Variable ||
                    type == STRING ||
                    (type is TypeExpr.Generic && (type.name == "List" || type.name == "Map")) ||
                    type == t("List") ||
                    type == t("Map")
            if (!ok) return "expects a String or List or Map, got ${type.render()}"
        }
        return null
    }
}

/** Runtime failure inside a builtin; the VM converts it to a structured error. */
internal class BuiltinFailure(
    message: String,
) : RuntimeException(message)

/** Canonical string form of a value, used by `str`, `print` and string concatenation. */
internal fun stringify(value: RotValue): String = RotValues.render(value)

private fun asDouble(
    value: RotValue,
    builtin: String,
): Double =
    when (value) {
        is RotValue.IntValue -> value.value.toDouble()
        is RotValue.FloatValue -> value.value
        else -> throw BuiltinFailure("Builtin '$builtin' expects a number, got ${value.typeName}")
    }

private fun asLong(
    value: RotValue,
    builtin: String,
): Long =
    when (value) {
        is RotValue.IntValue -> value.value
        is RotValue.FloatValue -> value.value.toLong()
        else -> throw BuiltinFailure("Builtin '$builtin' expects an Int, got ${value.typeName}")
    }

private fun asString(
    value: RotValue,
    builtin: String,
): String =
    (value as? RotValue.StringValue)?.value
        ?: throw BuiltinFailure("Builtin '$builtin' expects a String, got ${value.typeName}")

private fun asList(
    value: RotValue,
    builtin: String,
): List<RotValue> =
    (value as? RotValue.ListValue)?.values
        ?: throw BuiltinFailure("Builtin '$builtin' expects a List, got ${value.typeName}")

private fun asMap(
    value: RotValue,
    builtin: String,
): Map<String, RotValue> =
    (value as? RotValue.MapValue)?.entries
        ?: throw BuiltinFailure("Builtin '$builtin' expects a Map, got ${value.typeName}")

/** Executes a non-higher-order builtin. Throws [BuiltinFailure] on type/domain errors. */
internal fun executeBuiltin(
    builtin: Builtin,
    args: List<RotValue>,
    output: MutableList<String>,
): RotValue {
    fun name(): String = Builtins.signatures.first { it.builtin == builtin }.name
    return when (builtin) {
        Builtin.PRINT, Builtin.LOG -> {
            output += stringify(args[0])
            RotValue.UnitValue
        }
        Builtin.ABS ->
            when (val value = args[0]) {
                is RotValue.IntValue ->
                    if (value.value == Long.MIN_VALUE) {
                        throw BuiltinFailure("Builtin 'abs' overflowed for the minimum Int")
                    } else {
                        RotValue.IntValue(abs(value.value))
                    }
                is RotValue.FloatValue -> RotValue.FloatValue(abs(value.value))
                else -> throw BuiltinFailure("Builtin 'abs' expects a number, got ${value.typeName}")
            }
        Builtin.MIN, Builtin.MAX -> {
            // Int+Int stays exact Int: routing through Double would
            // lose precision past 2^53 and silently change the value.
            val aInt = args[0] as? RotValue.IntValue
            val bInt = args[1] as? RotValue.IntValue
            if (aInt != null && bInt != null) {
                RotValue.IntValue(
                    if (builtin == Builtin.MIN) {
                        minOf(aInt.value, bInt.value)
                    } else {
                        maxOf(aInt.value, bInt.value)
                    },
                )
            } else {
                val a = asDouble(args[0], name())
                val b = asDouble(args[1], name())
                RotValue.FloatValue(if (builtin == Builtin.MIN) min(a, b) else max(a, b))
            }
        }
        Builtin.CLAMP -> {
            val ints = args.map { it as? RotValue.IntValue }
            if (ints.all { it != null }) {
                val value = ints[0]!!.value
                val low = ints[1]!!.value
                val high = ints[2]!!.value
                if (low > high) {
                    throw BuiltinFailure("Builtin 'clamp' requires low <= high, got $low > $high")
                }
                RotValue.IntValue(value.coerceIn(low, high))
            } else {
                val value = asDouble(args[0], name())
                val low = asDouble(args[1], name())
                val high = asDouble(args[2], name())
                if (low > high) {
                    throw BuiltinFailure("Builtin 'clamp' requires low <= high, got $low > $high")
                }
                RotValue.FloatValue(value.coerceIn(low, high))
            }
        }
        Builtin.SQRT -> {
            val value = asDouble(args[0], name())
            if (value < 0.0) throw BuiltinFailure("Builtin 'sqrt' of a negative number: $value")
            RotValue.FloatValue(sqrt(value))
        }
        Builtin.FLOOR -> RotValue.IntValue(floor(asDouble(args[0], name())).toLong())
        Builtin.CEIL -> RotValue.IntValue(ceil(asDouble(args[0], name())).toLong())
        Builtin.LEN ->
            RotValue.IntValue(
                when (val value = args[0]) {
                    is RotValue.StringValue -> value.value.length.toLong()
                    is RotValue.ListValue -> value.values.size.toLong()
                    is RotValue.MapValue -> value.entries.size.toLong()
                    else -> throw BuiltinFailure(
                        "Builtin 'len' expects a String, List or Map, got ${value.typeName}",
                    )
                },
            )
        Builtin.STR -> RotValue.StringValue(stringify(args[0]))
        Builtin.INT ->
            when (val value = args[0]) {
                is RotValue.IntValue -> value
                is RotValue.FloatValue -> RotValue.IntValue(value.value.toLong())
                is RotValue.BoolValue -> RotValue.IntValue(if (value.value) 1 else 0)
                is RotValue.StringValue ->
                    value.value
                        .trim()
                        .toLongOrNull()
                        ?.let { RotValue.IntValue(it) }
                        ?: throw BuiltinFailure("Builtin 'int' cannot parse '${value.value}'")
                else -> throw BuiltinFailure("Builtin 'int' cannot convert ${value.typeName}")
            }
        Builtin.FLOAT ->
            when (val value = args[0]) {
                is RotValue.IntValue -> RotValue.FloatValue(value.value.toDouble())
                is RotValue.FloatValue -> value
                is RotValue.BoolValue -> RotValue.FloatValue(if (value.value) 1.0 else 0.0)
                is RotValue.StringValue ->
                    value.value
                        .trim()
                        .toDoubleOrNull()
                        ?.let { RotValue.FloatValue(it) }
                        ?: throw BuiltinFailure("Builtin 'float' cannot parse '${value.value}'")
                else -> throw BuiltinFailure("Builtin 'float' cannot convert ${value.typeName}")
            }
        Builtin.PUSH -> RotValue.ListValue(asList(args[0], name()) + args[1])
        Builtin.TYPE_OF -> RotValue.StringValue(args[0].typeName)
        Builtin.HASH_CODE -> RotValue.IntValue(RotValues.stableHash(args[0]))
        Builtin.ASSERT -> {
            val condition =
                args[0] as? RotValue.BoolValue
                    ?: throw BuiltinFailure("Builtin 'assert' expects a Bool, got ${args[0].typeName}")
            if (!condition.value) {
                val message = args.getOrNull(1)?.let { stringify(it) } ?: "assertion failed"
                throw BuiltinFailure(message)
            }
            RotValue.UnitValue
        }
        Builtin.ERROR -> throw BuiltinFailure(stringify(args[0]))
        Builtin.RANGE -> {
            val numbers = args.map { asLong(it, name()) }
            val (start, end, step) =
                when (numbers.size) {
                    1 -> Triple(0L, numbers[0], 1L)
                    2 -> Triple(numbers[0], numbers[1], 1L)
                    else -> Triple(numbers[0], numbers[1], numbers[2])
                }
            if (step == 0L) throw BuiltinFailure("Builtin 'range' step must not be zero")
            val values = mutableListOf<RotValue>()
            var current = start
            if (step > 0) {
                while (current < end) {
                    values += RotValue.IntValue(current)
                    if (values.size > MAX_BUILTIN_LIST) {
                        throw BuiltinFailure("Builtin 'range' exceeds $MAX_BUILTIN_LIST elements")
                    }
                    current += step
                }
            } else {
                while (current > end) {
                    values += RotValue.IntValue(current)
                    if (values.size > MAX_BUILTIN_LIST) {
                        throw BuiltinFailure("Builtin 'range' exceeds $MAX_BUILTIN_LIST elements")
                    }
                    current += step
                }
            }
            RotValue.ListValue(values)
        }
        Builtin.SIN -> RotValue.FloatValue(sin(asDouble(args[0], name())))
        Builtin.COS -> RotValue.FloatValue(cos(asDouble(args[0], name())))
        Builtin.TAN -> RotValue.FloatValue(tan(asDouble(args[0], name())))
        Builtin.ASIN -> RotValue.FloatValue(asin(asDouble(args[0], name())))
        Builtin.ACOS -> RotValue.FloatValue(acos(asDouble(args[0], name())))
        Builtin.ATAN -> RotValue.FloatValue(atan(asDouble(args[0], name())))
        Builtin.ATAN2 -> RotValue.FloatValue(atan2(asDouble(args[0], name()), asDouble(args[1], name())))
        Builtin.SINH -> RotValue.FloatValue(sinh(asDouble(args[0], name())))
        Builtin.COSH -> RotValue.FloatValue(cosh(asDouble(args[0], name())))
        Builtin.TANH -> RotValue.FloatValue(tanh(asDouble(args[0], name())))
        Builtin.EXP -> RotValue.FloatValue(exp(asDouble(args[0], name())))
        Builtin.LOG_NAT -> RotValue.FloatValue(ln(asDouble(args[0], name())))
        Builtin.LOG2 -> RotValue.FloatValue(log2(asDouble(args[0], name())))
        Builtin.LOG10 -> RotValue.FloatValue(log10(asDouble(args[0], name())))
        Builtin.POW_FN -> RotValue.FloatValue(asDouble(args[0], name()).pow(asDouble(args[1], name())))
        Builtin.SIGN -> RotValue.IntValue(sign(asDouble(args[0], name())).toLong())
        Builtin.ROUND -> RotValue.IntValue(round(asDouble(args[0], name())).toLong())
        Builtin.TRUNC -> RotValue.IntValue(truncate(asDouble(args[0], name())).toLong())
        Builtin.FRACT -> {
            val value = asDouble(args[0], name())
            RotValue.FloatValue(value - truncate(value))
        }
        Builtin.HYPOT -> RotValue.FloatValue(hypot(asDouble(args[0], name()), asDouble(args[1], name())))
        Builtin.DEG_TO_RAD -> RotValue.FloatValue(asDouble(args[0], name()) * Math.PI / 180.0)
        Builtin.RAD_TO_DEG -> RotValue.FloatValue(asDouble(args[0], name()) * 180.0 / Math.PI)
        Builtin.IS_NAN -> RotValue.BoolValue(asDouble(args[0], name()).isNaN())
        Builtin.IS_INFINITE -> RotValue.BoolValue(asDouble(args[0], name()).isInfinite())
        Builtin.LERP -> {
            val a = asDouble(args[0], name())
            val b = asDouble(args[1], name())
            val t = asDouble(args[2], name())
            RotValue.FloatValue(a + (b - a) * t)
        }
        Builtin.UPPER -> RotValue.StringValue(asString(args[0], name()).uppercase())
        Builtin.LOWER -> RotValue.StringValue(asString(args[0], name()).lowercase())
        Builtin.TRIM -> RotValue.StringValue(asString(args[0], name()).trim())
        Builtin.TRIM_START -> RotValue.StringValue(asString(args[0], name()).trimStart())
        Builtin.TRIM_END -> RotValue.StringValue(asString(args[0], name()).trimEnd())
        Builtin.STARTS_WITH ->
            RotValue.BoolValue(asString(args[0], name()).startsWith(asString(args[1], name())))
        Builtin.ENDS_WITH ->
            RotValue.BoolValue(asString(args[0], name()).endsWith(asString(args[1], name())))
        Builtin.CONTAINS ->
            RotValue.BoolValue(
                when (val target = args[0]) {
                    is RotValue.StringValue -> target.value.contains(asString(args[1], name()))
                    is RotValue.ListValue -> target.values.any { RotValues.deepEquals(it, args[1]) }
                    is RotValue.MapValue -> asString(args[1], name()) in target.entries
                    else -> throw BuiltinFailure(
                        "Builtin 'contains' expects a String, List or Map, got ${target.typeName}",
                    )
                },
            )
        Builtin.INDEX_OF, Builtin.LAST_INDEX_OF -> {
            val last = builtin == Builtin.LAST_INDEX_OF
            val index =
                when (val target = args[0]) {
                    is RotValue.StringValue -> {
                        val needle = asString(args[1], name())
                        if (last) target.value.lastIndexOf(needle) else target.value.indexOf(needle)
                    }
                    is RotValue.ListValue -> {
                        val indices =
                            target.values.indices.filter {
                                RotValues.deepEquals(target.values[it], args[1])
                            }
                        if (last) indices.lastOrNull() ?: -1 else indices.firstOrNull() ?: -1
                    }
                    else -> throw BuiltinFailure(
                        "Builtin '${name()}' expects a String or List, got ${target.typeName}",
                    )
                }
            RotValue.IntValue(index.toLong())
        }
        Builtin.SUBSTRING -> {
            val text = asString(args[0], name())
            val start = asLong(args[1], name()).toInt().coerceIn(0, text.length)
            val end =
                if (args.size > 2) {
                    asLong(args[2], name()).toInt().coerceIn(start, text.length)
                } else {
                    text.length
                }
            RotValue.StringValue(text.substring(start, end))
        }
        Builtin.REPLACE ->
            RotValue.StringValue(
                asString(args[0], name()).replace(asString(args[1], name()), asString(args[2], name())),
            )
        Builtin.SPLIT -> {
            val text = asString(args[0], name())
            val separator = asString(args[1], name())
            val parts =
                if (separator.isEmpty()) {
                    text.map { it.toString() }
                } else {
                    text.split(separator)
                }
            RotValue.ListValue(parts.map { RotValue.StringValue(it) })
        }
        Builtin.JOIN -> {
            val values = asList(args[0], name())
            val separator = if (args.size > 1) asString(args[1], name()) else ""
            RotValue.StringValue(values.joinToString(separator) { stringify(it) })
        }
        Builtin.REPEAT -> {
            val text = asString(args[0], name())
            val count = asLong(args[1], name())
            if (count < 0 || count > MAX_BUILTIN_LIST) {
                throw BuiltinFailure("Builtin 'repeat' count out of range: $count")
            }
            RotValue.StringValue(text.repeat(count.toInt()))
        }
        Builtin.PAD_START, Builtin.PAD_END -> {
            val text = asString(args[0], name())
            val width = asLong(args[1], name()).toInt()
            val pad = if (args.size > 2) asString(args[2], name()) else " "
            if (pad.isEmpty() || width <= text.length) {
                RotValue.StringValue(text)
            } else {
                val padding =
                    pad
                        .repeat((width - text.length + pad.length - 1) / pad.length)
                        .substring(0, width - text.length)
                RotValue.StringValue(
                    if (builtin == Builtin.PAD_START) padding + text else text + padding,
                )
            }
        }
        Builtin.CHAR_AT -> {
            val text = asString(args[0], name())
            val index = asLong(args[1], name())
            if (index < 0 || index >= text.length) {
                throw BuiltinFailure("Builtin 'charAt' index $index out of bounds for length ${text.length}")
            }
            RotValue.StringValue(text[index.toInt()].toString())
        }
        Builtin.CODE_POINT -> {
            val text = asString(args[0], name())
            if (text.isEmpty()) throw BuiltinFailure("Builtin 'codePoint' of an empty string")
            RotValue.IntValue(text.codePointAt(0).toLong())
        }
        Builtin.FROM_CODE_POINT -> {
            val code = asLong(args[0], name()).toInt()
            if (!Character.isValidCodePoint(code)) {
                throw BuiltinFailure("Builtin 'fromCodePoint' invalid code point $code")
            }
            RotValue.StringValue(String(Character.toChars(code)))
        }
        Builtin.REVERSE ->
            when (val value = args[0]) {
                is RotValue.ListValue -> RotValue.ListValue(value.values.reversed())
                is RotValue.StringValue -> RotValue.StringValue(value.value.reversed())
                else -> throw BuiltinFailure(
                    "Builtin 'reverse' expects a List or String, got ${value.typeName}",
                )
            }
        Builtin.FIRST -> asList(args[0], name()).firstOrNull() ?: RotValue.NullValue
        Builtin.LAST -> asList(args[0], name()).lastOrNull() ?: RotValue.NullValue
        Builtin.REST -> RotValue.ListValue(asList(args[0], name()).drop(1))
        Builtin.TAKE -> {
            val count = asLong(args[1], name()).toInt().coerceAtLeast(0)
            RotValue.ListValue(asList(args[0], name()).take(count))
        }
        Builtin.DROP -> {
            val count = asLong(args[1], name()).toInt().coerceAtLeast(0)
            RotValue.ListValue(asList(args[0], name()).drop(count))
        }
        Builtin.SLICE -> {
            val values = asList(args[0], name())
            val start = asLong(args[1], name()).toInt().coerceIn(0, values.size)
            val end =
                if (args.size > 2) {
                    asLong(args[2], name()).toInt().coerceIn(start, values.size)
                } else {
                    values.size
                }
            RotValue.ListValue(values.subList(start, end))
        }
        Builtin.SORT ->
            RotValue.ListValue(
                asList(args[0], name()).sortedWith { a, b -> RotValues.compare(a, b) },
            )
        Builtin.SUM, Builtin.PRODUCT -> {
            val values = asList(args[0], name())
            if (values.all { it is RotValue.IntValue }) {
                // Exact Int accumulation with checked overflow: a sum
                // that leaves the Int range is a typed error, never a
                // silently rounded Float or a wrapped value.
                var total = if (builtin == Builtin.SUM) 0L else 1L
                for (value in values) {
                    val number = (value as RotValue.IntValue).value
                    total =
                        try {
                            if (builtin == Builtin.SUM) {
                                Math.addExact(total, number)
                            } else {
                                Math.multiplyExact(total, number)
                            }
                        } catch (overflow: ArithmeticException) {
                            throw BuiltinFailure(
                                "Builtin '${name()}' overflowed the Int range",
                            )
                        }
                }
                RotValue.IntValue(total)
            } else {
                var total = if (builtin == Builtin.SUM) 0.0 else 1.0
                for (value in values) {
                    val number = asDouble(value, name())
                    total = if (builtin == Builtin.SUM) total + number else total * number
                }
                RotValue.FloatValue(total)
            }
        }
        Builtin.ZIP -> {
            val a = asList(args[0], name())
            val b = asList(args[1], name())
            RotValue.ListValue(
                a.zip(b).map { (x, y) -> RotValue.ListValue(listOf(x, y)) },
            )
        }
        Builtin.ENUMERATE ->
            RotValue.ListValue(
                asList(args[0], name()).mapIndexed { index, value ->
                    RotValue.ListValue(listOf(RotValue.IntValue(index.toLong()), value))
                },
            )
        Builtin.FLATTEN ->
            RotValue.ListValue(
                asList(args[0], name()).flatMap { asList(it, name()) },
            )
        Builtin.UNIQUE -> {
            val seen = mutableListOf<RotValue>()
            for (value in asList(args[0], name())) {
                if (seen.none { RotValues.deepEquals(it, value) }) seen += value
            }
            RotValue.ListValue(seen)
        }
        Builtin.COUNT_OF ->
            RotValue.IntValue(
                asList(args[0], name()).count { RotValues.deepEquals(it, args[1]) }.toLong(),
            )
        Builtin.KEYS ->
            RotValue.ListValue(
                asMap(args[0], name()).keys.map { RotValue.StringValue(it) },
            )
        Builtin.VALUES -> RotValue.ListValue(asMap(args[0], name()).values.toList())
        Builtin.ENTRIES ->
            RotValue.ListValue(
                asMap(args[0], name()).entries.map { (key, value) ->
                    RotValue.ListValue(listOf(RotValue.StringValue(key), value))
                },
            )
        Builtin.HAS_KEY -> RotValue.BoolValue(asString(args[1], name()) in asMap(args[0], name()))
        Builtin.GET_OR -> asMap(args[0], name())[asString(args[1], name())] ?: args[2]
        Builtin.MAP_PUT ->
            RotValue.MapValue(
                asMap(args[0], name()) + (asString(args[1], name()) to args[2]),
            )
        Builtin.MAP_REMOVE -> RotValue.MapValue(asMap(args[0], name()) - asString(args[1], name()))
        Builtin.IS_EMPTY_FN ->
            RotValue.BoolValue(
                when (val value = args[0]) {
                    is RotValue.StringValue -> value.value.isEmpty()
                    is RotValue.ListValue -> value.values.isEmpty()
                    is RotValue.MapValue -> value.entries.isEmpty()
                    else -> throw BuiltinFailure(
                        "Builtin 'isEmpty' expects a String, List or Map, got ${value.typeName}",
                    )
                },
            )
        Builtin.BOOL_FN -> RotValue.BoolValue(RotValues.truthy(args[0]))
        Builtin.PARSE_INT ->
            asString(args[0], name())
                .trim()
                .toLongOrNull()
                ?.let { RotValue.IntValue(it) } ?: RotValue.NullValue
        Builtin.PARSE_FLOAT ->
            asString(args[0], name())
                .trim()
                .toDoubleOrNull()
                ?.let { RotValue.FloatValue(it) } ?: RotValue.NullValue
        Builtin.JSON_PARSE ->
            when (
                val result =
                    dev.ma3d.rotlang.RotJson
                        .parse(asString(args[0], name()))
            ) {
                is dev.ma3d.rotlang.RotJson.ParseResult.Ok -> result.value
                is dev.ma3d.rotlang.RotJson.ParseResult.Failed ->
                    throw BuiltinFailure("Builtin 'jsonParse': ${result.error}")
            }
        Builtin.JSON_STRINGIFY ->
            try {
                RotValue.StringValue(
                    dev.ma3d.rotlang.RotJson
                        .stringify(args[0]),
                )
            } catch (e: IllegalArgumentException) {
                throw BuiltinFailure("Builtin 'jsonStringify': ${e.message}")
            }
        Builtin.REGEX_MATCH, Builtin.REGEX_FIND, Builtin.REGEX_REPLACE -> {
            val pattern = asString(args[0], name())
            val regex =
                when (val compiled = RotRegex.compile(pattern)) {
                    is RotRegex.CompileResult.Ok -> compiled.regex
                    is RotRegex.CompileResult.Failed ->
                        throw BuiltinFailure("Builtin '${name()}': invalid pattern: ${compiled.message}")
                }
            when (builtin) {
                Builtin.REGEX_MATCH ->
                    RotValue.BoolValue(regex.matchesEntire(asString(args[1], name())))
                Builtin.REGEX_FIND ->
                    regex
                        .find(asString(args[1], name()))
                        ?.let { RotValue.StringValue(it.value) } ?: RotValue.NullValue
                else ->
                    RotValue.StringValue(
                        regex.replaceAll(asString(args[1], name()), asString(args[2], name())),
                    )
            }
        }
        Builtin.IDENTITY -> args[0]
        Builtin.MAP_FN, Builtin.FILTER, Builtin.REDUCE, Builtin.ANY_FN, Builtin.ALL_FN,
        Builtin.FIND, Builtin.FIND_INDEX, Builtin.SORT_BY, Builtin.COUNT_WHERE,
        Builtin.FOR_EACH, Builtin.APPLY, Builtin.COMPOSE, Builtin.CONSTANT_FN,
        -> throw BuiltinFailure("Builtin '${name()}' is executed by the VM, not executeBuiltin")
    }
}

private const val MAX_BUILTIN_LIST: Int = 1_000_000
