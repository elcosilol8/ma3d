package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.RotJson
import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.RotValues

/**
 * Recording debugger for Rotlang. A run executes once with a trace hook and
 * records every line-step and breakpoint stop with local/global snapshots, so
 * a host UI can step forward/backward through the recording, inspect
 * variables and evaluate expressions in a stop's context. Because scripts
 * are deterministic and sandboxed, the recording is exact.
 */
public class RotlangDebugSession(
    private val host: HostRegistry = HostRegistry(),
    private val limits: VmLimits = VmLimits(),
    private val compileOptions: CompileOptions = CompileOptions(),
) {
    private val breakpoints: MutableSet<Int> = mutableSetOf()

    /** One recorded stop: a breakpoint hit or a line step. */
    public data class Stop(
        public val index: Int,
        public val functionName: String,
        public val line: Int,
        public val column: Int,
        public val locals: Map<String, RotValue>,
        public val globals: Map<String, RotValue>,
        public val callDepth: Int,
        public val instructionsExecuted: Long,
        public val isBreakpoint: Boolean,
    )

    public data class RunResult(
        public val stops: List<Stop>,
        public val steps: List<Stop>,
        public val result: VmResult,
        public val output: List<String>,
        public val compileErrors: List<ScriptError> = emptyList(),
    ) {
        /** Stop after [current] in step order, or null at the end. */
        public fun stepForward(current: Stop): Stop? = steps.getOrNull(current.index + 1)

        public fun stepBackward(current: Stop): Stop? = steps.getOrNull(current.index - 1)

        /** Next breakpoint stop strictly after [current]. */
        public fun continueToBreakpoint(current: Stop): Stop? = stops.firstOrNull { it.index > current.index }
    }

    public fun setBreakpoint(line: Int) {
        require(line >= 1) { "Breakpoint line is 1-based" }
        breakpoints += line
    }

    public fun clearBreakpoint(line: Int) {
        breakpoints -= line
    }

    public fun clearBreakpoints() {
        breakpoints.clear()
    }

    public fun breakpoints(): Set<Int> = breakpoints.toSet()

    /**
     * Compiles [source], runs its initializer and then calls [function] with
     * [arguments], recording stops. Compile failure is reported in the result
     * instead of throwing.
     */
    public fun run(
        source: String,
        function: String? = null,
        arguments: List<RotValue> = emptyList(),
    ): RunResult {
        val compiled =
            when (val result = Rotlang.compile(source, host, compileOptions)) {
                is CompileResult.Ok -> result.module
                is CompileResult.Failed -> return RunResult(
                    stops = emptyList(),
                    steps = emptyList(),
                    result =
                        VmResult.Err(
                            VmError.NotLoaded(result.errors.firstOrNull()?.message ?: "compile failed"),
                            result.errors.firstOrNull()?.span,
                            0,
                        ),
                    output = emptyList(),
                    compileErrors = result.errors,
                )
            }
        val globals = ScriptGlobals(compiled.globals.size)
        val output = mutableListOf<String>()
        val steps = mutableListOf<Stop>()
        val stops = mutableListOf<Stop>()
        var lastLine = -1
        var lastFunction = ""
        val vm =
            RotVm(host, limits) { event ->
                val lineChanged = event.span.line != lastLine || event.functionName != lastFunction
                if (lineChanged) {
                    lastLine = event.span.line
                    lastFunction = event.functionName
                    val globalsSnapshot = LinkedHashMap<String, RotValue>()
                    compiled.globals.forEachIndexed { index, info ->
                        globals.values[index]?.let { globalsSnapshot[info.name] = it }
                    }
                    val isBreakpoint = event.span.line in breakpoints
                    val stop =
                        Stop(
                            index = steps.size,
                            functionName = event.functionName,
                            line = event.span.line,
                            column = event.span.column,
                            locals = event.locals,
                            globals = globalsSnapshot,
                            callDepth = event.callDepth,
                            instructionsExecuted = event.instructionsExecuted,
                            isBreakpoint = isBreakpoint,
                        )
                    steps += stop
                    if (isBreakpoint) stops += stop
                }
            }
        val initResult = vm.runInitializer(compiled, globals, output)
        val result =
            if (initResult is VmResult.Err || function == null) {
                initResult
            } else {
                vm.call(compiled, function, arguments, globals, output)
            }
        return RunResult(stops, steps, result, output.toList())
    }

    /**
     * Evaluates [expression] with a stop's locals and globals in scope.
     * Only data values (numbers, strings, bools, null, lists, maps) can be
     * injected; function values are skipped. Returns the value or an error
     * message.
     */
    public fun evaluate(
        expression: String,
        stop: Stop,
    ): RotResult2 {
        val declarations = StringBuilder()
        val visible = LinkedHashMap<String, RotValue>()
        visible.putAll(stop.globals)
        visible.putAll(stop.locals)
        for ((name, value) in visible) {
            if (!name.matches(Regex("[A-Za-z_][A-Za-z0-9_]*"))) continue
            val literal = dataLiteral(value) ?: continue
            declarations
                .append("let ")
                .append(name)
                .append(" = ")
                .append(literal)
                .append("\n")
        }
        val source =
            declarations.toString() +
                "fn __evaluate() { return ($expression) }\n"
        val module = ScriptModule(host, limits, compileOptions)
        return when (val load = module.load(source)) {
            is LoadResult.Ok ->
                when (val result = module.call("__evaluate")) {
                    is VmResult.Ok -> RotResult2.Ok(result.value)
                    is VmResult.Err -> RotResult2.Err(result.error.message)
                }
            is LoadResult.CompileFailed ->
                RotResult2.Err(load.errors.firstOrNull()?.message ?: "compile failed")
            is LoadResult.RuntimeFailed -> RotResult2.Err(load.error.message)
        }
    }

    /** Watch expressions evaluated at every stop of a run. */
    public fun watch(
        run: RunResult,
        expressions: List<String>,
    ): List<Map<String, String>> =
        run.stops.map { stop ->
            expressions.associateWith { expression ->
                when (val result = evaluate(expression, stop)) {
                    is RotResult2.Ok -> RotValues.render(result.value)
                    is RotResult2.Err -> "error: ${result.message}"
                }
            }
        }

    private fun dataLiteral(value: RotValue): String? =
        when (value) {
            is RotValue.IntValue -> value.value.toString()
            is RotValue.FloatValue ->
                if (value.value.isFinite()) RotValues.renderFloat(value.value) else null
            is RotValue.BoolValue -> value.value.toString()
            is RotValue.StringValue -> RotJson.quote(value.value)
            RotValue.NullValue -> "null"
            is RotValue.ListValue -> {
                val parts = value.values.map { dataLiteral(it) ?: return null }
                parts.joinToString(", ", "[", "]")
            }
            is RotValue.MapValue -> {
                val parts =
                    value.entries.map { (key, entry) ->
                        val literal = dataLiteral(entry) ?: return null
                        "${RotJson.quote(key)}: $literal"
                    }
                parts.joinToString(", ", "{", "}")
            }
            RotValue.UnitValue, is RotValue.FunctionValue -> null
        }

    /** Evaluation outcome: a value or an error message. */
    public sealed interface RotResult2 {
        public data class Ok(
            public val value: RotValue,
        ) : RotResult2

        public data class Err(
            public val message: String,
        ) : RotResult2
    }
}
