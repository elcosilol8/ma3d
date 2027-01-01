package dev.ma3d.cli

/**
 * One accepted option of a toolchain command. [name] is the long form
 * without dashes (`--frames`); [shortName] an optional single letter
 * (`-f`). Options either are boolean flags or take one value, given as
 * `--frames 60`, `--frames=60` or `-f 60`.
 */
public data class OptionSpec(
    public val name: String,
    public val takesValue: Boolean = false,
    public val shortName: Char? = null,
    public val valueName: String = "VALUE",
    public val help: String = "",
) {
    public fun usage(): String {
        val short = shortName?.let { "-$it, " } ?: ""
        val value = if (takesValue) " <$valueName>" else ""
        return "$short--$name$value"
    }
}

/** Result of parsing command arguments against a list of [OptionSpec]. */
public class ParsedOptions internal constructor(
    public val positional: List<String>,
    private val flags: Set<String>,
    private val values: Map<String, String>,
    public val errors: List<String>,
) {
    public val isValid: Boolean get() = errors.isEmpty()

    public fun hasFlag(name: String): Boolean = name in flags

    public fun value(name: String): String? = values[name]

    public fun valueOr(
        name: String,
        fallback: String,
    ): String = values[name] ?: fallback

    /** Integer value of an option, or null when absent/unparseable. */
    public fun intValue(name: String): Int? = values[name]?.toIntOrNull()

    public fun doubleValue(name: String): Double? = values[name]?.toDoubleOrNull()
}

/**
 * Small deterministic argument parser shared by every toolchain
 * command. Unknown options and missing values are collected as errors
 * (the caller turns them into exit code 2) instead of throwing, and
 * `--` stops option parsing so paths starting with dashes still work.
 */
public object Options {
    public fun parse(
        args: List<String>,
        specs: List<OptionSpec>,
    ): ParsedOptions {
        val byName = specs.associateBy { it.name }
        val byShort = specs.mapNotNull { spec -> spec.shortName?.let { it to spec } }.toMap()
        val positional = mutableListOf<String>()
        val flags = mutableSetOf<String>()
        val values = mutableMapOf<String, String>()
        val errors = mutableListOf<String>()
        var onlyPositional = false
        var index = 0
        while (index < args.size) {
            val arg = args[index]
            when {
                onlyPositional -> positional += arg
                arg == "--" -> onlyPositional = true
                arg.startsWith("--") && arg.length > 2 -> {
                    val body = arg.drop(2)
                    val name = body.substringBefore('=')
                    val inline = if ('=' in body) body.substringAfter('=') else null
                    val spec = byName[name]
                    if (spec == null) {
                        errors += "unknown option: --$name"
                    } else if (!spec.takesValue) {
                        if (inline != null) {
                            errors += "option --$name takes no value"
                        } else {
                            flags += spec.name
                        }
                    } else if (inline != null) {
                        values[spec.name] = inline
                    } else if (index + 1 < args.size) {
                        values[spec.name] = args[index + 1]
                        index++
                    } else {
                        errors += "option --$name needs a value"
                    }
                }
                arg.startsWith("-") && arg.length == 2 && arg[1].isLetter() -> {
                    val spec = byShort[arg[1]]
                    if (spec == null) {
                        errors += "unknown option: $arg"
                    } else if (!spec.takesValue) {
                        flags += spec.name
                    } else if (index + 1 < args.size) {
                        values[spec.name] = args[index + 1]
                        index++
                    } else {
                        errors += "option $arg needs a value"
                    }
                }
                else -> positional += arg
            }
            index++
        }
        return ParsedOptions(positional, flags, values, errors)
    }

    /** Help lines for [specs], aligned for `ma3d help <command>`. */
    public fun helpLines(specs: List<OptionSpec>): List<String> {
        if (specs.isEmpty()) return emptyList()
        val width = specs.maxOf { it.usage().length }
        return specs.map { spec ->
            val usage = spec.usage().padEnd(width)
            if (spec.help.isEmpty()) "  $usage" else "  $usage  ${spec.help}"
        }
    }
}
