package dev.ma3d.cli

/** Severity of a [Diagnostic]. Only [ERROR] fails a command. */
public enum class Severity {
    ERROR,
    WARNING,
    INFO,
    ;

    public fun label(): String = name.lowercase()
}

/**
 * One structured problem or note reported by `check`, `build` or
 * `doctor`. [code] is a stable identifier (E1xx project layout, E2xx
 * descriptor, E3xx scripts, W1xx warnings) so Studio and CI can match
 * on it without parsing prose; [path] is project-relative when known.
 */
public data class Diagnostic(
    public val code: String,
    public val severity: Severity,
    public val message: String,
    public val path: String? = null,
    public val line: Int? = null,
) {
    public fun render(): String {
        val where =
            when {
                path != null && line != null -> " $path:$line"
                path != null -> " $path"
                else -> ""
            }
        return "${severity.label()}[$code]$where: $message"
    }

    public fun toJson(): JsonValue =
        jsonObj(
            "code" to JsonValue.Str(code),
            "severity" to JsonValue.Str(severity.label()),
            "message" to JsonValue.Str(message),
            "path" to (path?.let { JsonValue.Str(it) } ?: JsonValue.Null),
            "line" to (line?.let { JsonValue.Num(it.toLong()) } ?: JsonValue.Null),
        )

    public companion object {
        public fun error(
            code: String,
            message: String,
            path: String? = null,
            line: Int? = null,
        ): Diagnostic = Diagnostic(code, Severity.ERROR, message, path, line)

        public fun warning(
            code: String,
            message: String,
            path: String? = null,
        ): Diagnostic = Diagnostic(code, Severity.WARNING, message, path)

        public fun info(
            code: String,
            message: String,
            path: String? = null,
        ): Diagnostic = Diagnostic(code, Severity.INFO, message, path)
    }
}

/** Ordered diagnostics with the counts and renderings commands need. */
public class Diagnostics(
    public val items: List<Diagnostic>,
) {
    public val errors: List<Diagnostic> get() = items.filter { it.severity == Severity.ERROR }
    public val warnings: List<Diagnostic> get() = items.filter { it.severity == Severity.WARNING }
    public val hasErrors: Boolean get() = errors.isNotEmpty()

    public fun renderLines(): List<String> = items.map { it.render() }

    public fun summary(): String = "${errors.size} error(s), ${warnings.size} warning(s)"

    public fun toJson(): JsonValue = JsonValue.Arr(items.map { it.toJson() })

    public companion object {
        public val EMPTY: Diagnostics = Diagnostics(emptyList())
    }
}

/** Mutable collector so validators can report everything in one pass. */
public class DiagnosticSink {
    private val items = mutableListOf<Diagnostic>()

    public fun add(diagnostic: Diagnostic) {
        items += diagnostic
    }

    public fun error(
        code: String,
        message: String,
        path: String? = null,
        line: Int? = null,
    ) {
        items += Diagnostic.error(code, message, path, line)
    }

    public fun warning(
        code: String,
        message: String,
        path: String? = null,
    ) {
        items += Diagnostic.warning(code, message, path)
    }

    public fun info(
        code: String,
        message: String,
        path: String? = null,
    ) {
        items += Diagnostic.info(code, message, path)
    }

    public fun build(): Diagnostics = Diagnostics(items.toList())
}
