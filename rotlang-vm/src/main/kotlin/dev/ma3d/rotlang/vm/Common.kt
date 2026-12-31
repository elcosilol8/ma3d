package dev.ma3d.rotlang.vm

/**
 * Source position of a token, AST node or bytecode instruction.
 * [line] and [column] are 1-based; [offset] is the 0-based character offset
 * and [length] the span length in characters.
 */
public data class SourceSpan(
    public val line: Int,
    public val column: Int,
    public val offset: Int,
    public val length: Int,
) {
    override fun toString(): String = "$line:$column"
}

/** Pipeline stage that produced a [ScriptError]. */
public enum class ErrorKind {
    LEX,
    PARSE,
    CHECK,
    RUNTIME,
}

/** Structured compile-time diagnostic. Errors are data, never exceptions across the API. */
public data class ScriptError(
    public val kind: ErrorKind,
    public val message: String,
    public val span: SourceSpan?,
) {
    override fun toString(): String = if (span != null) "$kind error at $span: $message" else "$kind error: $message"
}

/**
 * Static types of the Rotlang subset implemented by this module.
 *
 * Int and Float are distinct (matching the frozen [dev.ma3d.rotlang.RotValue]
 * contract); Int widens to Float where a Float is expected and in mixed
 * arithmetic. [LIST] is unparameterised in this subset: element access yields
 * [ANY]. [ANY] is the escape hatch for unannotated parameters and host
 * signatures whose type name is outside this set; ANY values are checked at
 * runtime by the VM instead.
 */
public enum class RotType {
    INT,
    FLOAT,
    BOOL,
    STRING,
    UNIT,
    LIST,
    ANY,
    MAP,
    NULL,
    FUNCTION,
    ;

    public val displayName: String
        get() =
            when (this) {
                INT -> "Int"
                FLOAT -> "Float"
                BOOL -> "Bool"
                STRING -> "String"
                UNIT -> "Unit"
                LIST -> "List"
                ANY -> "Any"
                MAP -> "Map"
                NULL -> "Null"
                FUNCTION -> "Function"
            }

    public val isNumeric: Boolean
        get() = this == INT || this == FLOAT

    public companion object {
        /** Parses a type name as written in source or in a host signature; null if unknown. */
        public fun fromName(name: String): RotType? =
            when (name) {
                "Int" -> INT
                "Float", "Double" -> FLOAT
                "Bool", "Boolean" -> BOOL
                "String" -> STRING
                "Unit" -> UNIT
                "List" -> LIST
                "Any" -> ANY
                "Map" -> MAP
                "Null" -> NULL
                "Function" -> FUNCTION
                else -> null
            }
    }
}

/** True when a value of type [actual] may be used where [expected] is required. */
internal fun isAssignable(
    actual: RotType,
    expected: RotType,
): Boolean =
    actual == expected ||
        actual == RotType.ANY ||
        expected == RotType.ANY ||
        (actual == RotType.INT && expected == RotType.FLOAT)

/** Result type of a numeric binary operation, or null when not numeric. */
internal fun numericResult(
    left: RotType,
    right: RotType,
): RotType? =
    when {
        left == RotType.FLOAT || right == RotType.FLOAT -> RotType.FLOAT
        left == RotType.INT && right == RotType.INT -> RotType.INT
        left == RotType.ANY || right == RotType.ANY -> RotType.ANY
        else -> null
    }
