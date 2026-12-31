package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.RotValues

/**
 * Interactive Rotlang REPL as a model: feed it one line (or block) at a time,
 * it answers with output lines. Declarations and statements accumulate;
 * a bare expression prints its value; multi-line input is detected by
 * bracket balance and reported as [ReplOutput.needsMoreInput] until complete.
 * Commands: `:help`, `:reset`, `:vars`, `:fns`, `:type <expr>`, `:quit`.
 * A failing input rolls back and does not poison the session.
 */
public class RotlangRepl(
    private val host: HostRegistry = HostRegistry(),
    private val limits: VmLimits = VmLimits(),
    private val compileOptions: CompileOptions = CompileOptions(),
) {
    public data class ReplOutput(
        public val lines: List<String>,
        public val isError: Boolean = false,
        public val needsMoreInput: Boolean = false,
        public val shouldQuit: Boolean = false,
    )

    private val accumulated: MutableList<String> = mutableListOf()
    private var pending: StringBuilder? = null
    private var lastModule: ScriptModule? = null
    private var expressionCounter: Int = 0

    public fun history(): List<String> = accumulated.toList()

    public fun reset() {
        accumulated.clear()
        pending = null
        lastModule = null
    }

    public fun eval(input: String): ReplOutput {
        val trimmed = input.trim()
        if (pending == null && trimmed.startsWith(":")) {
            return command(trimmed)
        }
        val combined =
            if (pending != null) {
                pending!!.append("\n").append(input)
                pending.toString()
            } else {
                input
            }
        if (needsMore(combined)) {
            pending = StringBuilder(combined)
            return ReplOutput(emptyList(), needsMoreInput = true)
        }
        pending = null
        if (combined.isBlank()) return ReplOutput(emptyList())
        return execute(combined)
    }

    private fun needsMore(source: String): Boolean {
        var depth = 0
        var inString = false
        var escaped = false
        for (ch in source) {
            when {
                escaped -> escaped = false
                ch == '\\' && inString -> escaped = true
                ch == '"' -> inString = !inString
                inString -> Unit
                ch == '{' || ch == '(' || ch == '[' -> depth++
                ch == '}' || ch == ')' || ch == ']' -> depth--
            }
        }
        if (depth > 0 || inString) return true
        val last = source.trimEnd().lastOrNull()
        return last == '+' ||
            last == '-' ||
            last == '*' ||
            last == '/' ||
            last == ',' ||
            last == '=' ||
            last == '|' ||
            last == '&'
    }

    private fun execute(input: String): ReplOutput {
        // A bare expression prints its value via a synthetic global.
        val parsed = Rotlang.parse(input)
        val isExpression =
            parsed is ParseResult.Ok &&
                parsed.program.functions.isEmpty() &&
                parsed.program.body.size == 1 &&
                parsed.program.body[0] is Stmt.Expression
        val chunk =
            if (isExpression) {
                val name = "__repl${expressionCounter++}"
                "let $name = (${input.trim().removeSuffix(";")})\nprint($name)\n"
            } else {
                input
            }
        val candidate = accumulated + chunk
        val source = candidate.joinToString("\n")
        val module = ScriptModule(host, limits, compileOptions)
        return when (val load = module.load(source)) {
            is LoadResult.Ok -> {
                accumulated += chunk
                val previousOutput = lastModule?.output?.size ?: 0
                lastModule = module
                ReplOutput(module.output.drop(previousOutput))
            }
            is LoadResult.CompileFailed ->
                ReplOutput(
                    load.errors.map { it.toString() },
                    isError = true,
                )
            is LoadResult.RuntimeFailed ->
                ReplOutput(
                    listOf("Runtime error: ${load.error.message}"),
                    isError = true,
                )
        }
    }

    private fun command(input: String): ReplOutput {
        val parts = input.split(Regex("\\s+"), limit = 2)
        return when (parts[0]) {
            ":help" ->
                ReplOutput(
                    listOf(
                        "Rotlang REPL commands:",
                        "  :help          this help",
                        "  :vars          list globals with values",
                        "  :fns           list functions",
                        "  :type <expr>   show the runtime type of an expression",
                        "  :reset         clear the session",
                        "  :quit          exit",
                        "Declarations and statements accumulate; a bare expression prints its value.",
                    ),
                )
            ":reset" -> {
                reset()
                ReplOutput(listOf("Session reset."))
            }
            ":quit", ":exit" -> ReplOutput(listOf("Bye."), shouldQuit = true)
            ":vars" -> {
                val module = lastModule
                if (module == null) {
                    ReplOutput(listOf("(no variables yet)"))
                } else {
                    val globals =
                        module
                            .globals()
                            .filterKeys { !it.startsWith("__repl") }
                    if (globals.isEmpty()) {
                        ReplOutput(listOf("(no variables yet)"))
                    } else {
                        ReplOutput(
                            globals.entries.sortedBy { it.key }.map { (name, value) ->
                                "$name: ${value.typeName} = ${RotValues.render(value)}"
                            },
                        )
                    }
                }
            }
            ":fns" -> {
                val names =
                    lastModule
                        ?.functionNames()
                        ?.filter { !it.startsWith("$") }
                        ?: emptyList()
                ReplOutput(
                    if (names.isEmpty()) listOf("(no functions yet)") else names.sorted(),
                )
            }
            ":type" -> {
                val expression = parts.getOrNull(1)?.trim()
                if (expression.isNullOrEmpty()) {
                    ReplOutput(listOf("Usage: :type <expr>"), isError = true)
                } else {
                    val source =
                        (accumulated + "fn __replType() { return typeOf(($expression)) }")
                            .joinToString("\n")
                    val module = ScriptModule(host, limits, compileOptions)
                    when (val load = module.load(source)) {
                        is LoadResult.Ok ->
                            when (val result = module.call("__replType")) {
                                is VmResult.Ok ->
                                    ReplOutput(
                                        listOf((result.value as? RotValue.StringValue)?.value ?: "?"),
                                    )
                                is VmResult.Err ->
                                    ReplOutput(listOf(result.error.message), isError = true)
                            }
                        is LoadResult.CompileFailed ->
                            ReplOutput(
                                load.errors.map { it.toString() },
                                isError = true,
                            )
                        is LoadResult.RuntimeFailed ->
                            ReplOutput(
                                listOf(load.error.message),
                                isError = true,
                            )
                    }
                }
            }
            else -> ReplOutput(listOf("Unknown command ${parts[0]} (try :help)"), isError = true)
        }
    }
}
