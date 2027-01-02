package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.HostError
import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.HostResult
import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.RotValues
import kotlin.math.pow

/** Sandbox limits for one VM invocation (initializer run or function call). */
public data class VmLimits(
    public val maxInstructions: Long = 10_000_000,
    public val maxCallDepth: Int = 256,
    public val maxStackSize: Int = 8_192,
    public val maxRangeSize: Int = 100_000,
) {
    init {
        require(maxInstructions > 0) { "maxInstructions must be positive" }
        require(maxCallDepth > 0) { "maxCallDepth must be positive" }
        require(maxStackSize > 0) { "maxStackSize must be positive" }
        require(maxRangeSize > 0) { "maxRangeSize must be positive" }
    }
}

/** Structured runtime failure. Script errors are data, never thrown across the API. */
public sealed interface VmError {
    public val message: String

    public data class InstructionLimit(
        public val limit: Long,
    ) : VmError {
        override val message: String = "Instruction limit of $limit exceeded (possible infinite loop)"
    }

    public data class CallDepthLimit(
        public val limit: Int,
    ) : VmError {
        override val message: String = "Call depth limit of $limit exceeded (possible infinite recursion)"
    }

    public data class StackLimit(
        public val limit: Int,
    ) : VmError {
        override val message: String = "Value stack limit of $limit exceeded"
    }

    public data class DivisionByZero(
        public val operation: String,
    ) : VmError {
        override val message: String = "Division by zero in '$operation'"
    }

    public data class ArithmeticOverflow(
        public val operation: String,
    ) : VmError {
        override val message: String = "Integer overflow in '$operation'"
    }

    public data class TypeError(
        override val message: String,
    ) : VmError

    public data class IndexOutOfBounds(
        public val index: Long,
        public val size: Int,
    ) : VmError {
        override val message: String = "Index $index out of bounds for size $size"
    }

    public data class RangeTooLarge(
        public val size: Long,
        public val limit: Int,
    ) : VmError {
        override val message: String = "Range of $size elements exceeds the limit of $limit"
    }

    public data class UninitializedGlobal(
        public val name: String,
    ) : VmError {
        override val message: String = "Global '$name' read before its initializer ran"
    }

    public data class UnknownFunction(
        public val name: String,
    ) : VmError {
        override val message: String = "Unknown script function '$name'"
    }

    public data class ArityMismatch(
        public val name: String,
        public val expected: Int,
        public val actual: Int,
    ) : VmError {
        override val message: String = "Function '$name' expects $expected argument(s), got $actual"
    }

    public data class HostFailed(
        public val error: HostError,
    ) : VmError {
        override val message: String = error.message
    }

    public data class NotLoaded(
        public val detail: String,
    ) : VmError {
        override val message: String = detail
    }

    /** An uncaught `throw` (or `error(...)`) value escaping the script. */
    public data class Thrown(
        public val value: RotValue,
    ) : VmError {
        override val message: String = "Uncaught throw: ${RotValues.render(value)}"
    }
}

/** Outcome of one VM invocation, with the source span of any failure. */
public sealed interface VmResult {
    public val instructionsExecuted: Long

    public data class Ok(
        public val value: RotValue,
        override val instructionsExecuted: Long,
    ) : VmResult

    public data class Err(
        public val error: VmError,
        public val span: SourceSpan?,
        override val instructionsExecuted: Long,
    ) : VmResult
}

/**
 * Mutable global-variable storage for one loaded module instance.
 * Slots start uninitialized; reading one before its initializer ran is a
 * structured [VmError.UninitializedGlobal].
 */
public class ScriptGlobals internal constructor(
    public val size: Int,
) {
    internal val values: Array<RotValue?> = arrayOfNulls(size)

    internal fun snapshot(): Array<RotValue?> = values.copyOf()

    internal fun restore(snapshot: Array<RotValue?>) {
        snapshot.copyInto(values)
    }
}

/** One instruction about to execute, delivered to the VM trace hook (debugger). */
public data class TraceEvent(
    public val functionName: String,
    public val instructionIndex: Int,
    public val op: Op,
    public val span: SourceSpan,
    public val locals: Map<String, RotValue>,
    public val stackDepth: Int,
    public val callDepth: Int,
    public val instructionsExecuted: Long,
)

/**
 * Stack-based bytecode VM with call frames, closures, exception handlers,
 * generators and a hard instruction budget.
 *
 * Every invocation (initializer or function call) gets a fresh budget from
 * [VmLimits]; exceeding it, the call-depth limit or the stack limit stops
 * execution with a structured error instead of hanging the host. Values that
 * cross statically-typed slots (locals, globals, parameters, returns) are
 * validated dynamically against their rich type, which is what makes
 * `Any`-typed code safe. `throw` and ordinary runtime errors are catchable
 * with `try`/`catch` (runtime errors arrive as a map with `message`, `kind`,
 * `line`, `column`); sandbox limit failures are not catchable. Host calls go
 * through the existing [HostRegistry] contract unchanged.
 *
 * [traceHook], when set, is called before every instruction; the debugger
 * builds on it. It must not throw.
 */
public class RotVm(
    private val host: HostRegistry,
    public val limits: VmLimits = VmLimits(),
    private val traceHook: ((TraceEvent) -> Unit)? = null,
) {
    private class Failure(
        val error: VmError,
        val span: SourceSpan?,
        val thrown: RotValue? = null,
        val catchable: Boolean = true,
    ) : RuntimeException(error.message)

    private class Frame(
        val function: CompiledFunction,
        val locals: Array<RotValue>,
        val stackBase: Int,
        val captureStore: MutableList<RotValue>? = null,
    ) {
        var ip: Int = 0
        val yielded: MutableList<RotValue> = mutableListOf()
    }

    private class Handler(
        val frameIndex: Int,
        val catchIp: Int,
        val stackSize: Int,
    )

    /**
     * Control-flow signal carrying a suspension request out of the
     * interpreter loop. All interpreter state (frames, value stack,
     * handlers) lives in [Execution] lists, so unwinding the Kotlin stack
     * loses nothing: resuming pushes the wakeup value and re-enters the
     * loop exactly after the suspension instruction.
     */
    private class SuspendSignal(
        val request: SuspensionRequest,
        val span: SourceSpan?,
    ) : RuntimeException("suspended")

    /** Outcome of one coroutine slice: finished, or suspended with a request. */
    internal sealed interface ExecutionOutcome {
        data class Completed(
            val result: VmResult,
        ) : ExecutionOutcome

        data class Suspended(
            val request: SuspensionRequest,
            val span: SourceSpan?,
        ) : ExecutionOutcome
    }

    internal fun newExecution(
        module: CompiledModule,
        globals: ScriptGlobals,
        output: MutableList<String>,
        scheduler: CoroutineScheduler?,
        taskId: Long,
    ): Execution = Execution(module, globals, output, emptySet(), scheduler, taskId)

    /**
     * Runs the module initializer. [preservedGlobals] keeps hot-reloaded
     * state (see ScriptModule). With a [scheduler], top-level `launch`
     * works in the initializer; the tasks run when the host advances it.
     */
    public fun runInitializer(
        module: CompiledModule,
        globals: ScriptGlobals,
        output: MutableList<String>,
        preservedGlobals: Set<Int> = emptySet(),
        scheduler: CoroutineScheduler? = null,
    ): VmResult =
        Execution(module, globals, output, preservedGlobals, scheduler, 0)
            .runEntry(module.initializer, emptyList())

    /**
     * Calls a user function by name with already-marshalled host-boundary
     * values. Suspend functions cannot be called this way (launch them
     * through a [CoroutineScheduler]); with a [scheduler] a plain function
     * may `launch`/`async` child coroutines that run on later advances.
     */
    public fun call(
        module: CompiledModule,
        name: String,
        arguments: List<RotValue>,
        globals: ScriptGlobals,
        output: MutableList<String>,
        scheduler: CoroutineScheduler? = null,
    ): VmResult {
        val function =
            module.function(name)
                ?: return VmResult.Err(VmError.UnknownFunction(name), null, 0)
        if (arguments.size != function.parameterTypes.size) {
            return VmResult.Err(
                VmError.ArityMismatch(name, function.parameterTypes.size, arguments.size),
                null,
                0,
            )
        }
        if (function.isSuspend) {
            return VmResult.Err(
                VmError.TypeError(
                    "'$name' is a suspend function; launch it through the coroutine " +
                        "scheduler (ScriptModule.coroutines.launchFunction)",
                ),
                null,
                0,
            )
        }
        return Execution(module, globals, output, emptySet(), scheduler, 0)
            .runEntry(function, arguments)
    }

    internal inner class Execution(
        private val module: CompiledModule,
        private val globals: ScriptGlobals,
        private val output: MutableList<String>,
        private val preservedGlobals: Set<Int>,
        private val scheduler: CoroutineScheduler? = null,
        private val taskId: Long = 0,
    ) {
        private val stack: MutableList<RotValue> = mutableListOf()
        private val frames: MutableList<Frame> = mutableListOf()
        private val handlers: MutableList<Handler> = mutableListOf()
        private var executed: Long = 0
        private val functionByName: Map<String, CompiledFunction> =
            module.functions.associateBy { it.name }

        fun runEntry(
            entry: CompiledFunction,
            arguments: List<RotValue>,
        ): VmResult =
            when (val outcome = startEntry(entry, arguments)) {
                is ExecutionOutcome.Completed -> outcome.result
                is ExecutionOutcome.Suspended ->
                    VmResult.Err(
                        VmError.TypeError(
                            "Script suspended outside a coroutine; suspend functions " +
                                "must run through the coroutine scheduler",
                        ),
                        outcome.span,
                        executed,
                    )
            }

        private fun startEntry(
            entry: CompiledFunction,
            arguments: List<RotValue>,
        ): ExecutionOutcome =
            try {
                executed = 0
                frames += newFrame(entry, arguments, null)
                ExecutionOutcome.Completed(VmResult.Ok(runUntil(0), executed))
            } catch (signal: SuspendSignal) {
                ExecutionOutcome.Suspended(signal.request, signal.span)
            } catch (failure: Failure) {
                ExecutionOutcome.Completed(
                    VmResult.Err(failure.error, failure.span, executed),
                )
            }

        /** Starts a coroutine whose entry is a named script function. */
        fun startFunction(
            name: String,
            arguments: List<RotValue>,
        ): ExecutionOutcome {
            val function =
                functionByName[name]
                    ?: return ExecutionOutcome.Completed(
                        VmResult.Err(VmError.UnknownFunction(name), null, 0),
                    )
            return startEntry(function, arguments)
        }

        /** Starts a coroutine whose entry is a closure value (`launch { }`). */
        fun startClosure(closure: RotValue): ExecutionOutcome =
            try {
                executed = 0
                val value = invokeValue(closure, emptyList(), ENTRY_SPAN)
                ExecutionOutcome.Completed(VmResult.Ok(value, executed))
            } catch (signal: SuspendSignal) {
                ExecutionOutcome.Suspended(signal.request, signal.span)
            } catch (failure: Failure) {
                ExecutionOutcome.Completed(
                    VmResult.Err(failure.error, failure.span, executed),
                )
            }

        /** Resumes a suspended coroutine, delivering [value] at the suspension point. */
        fun resume(value: RotValue): ExecutionOutcome =
            try {
                executed = 0
                stack += value
                ExecutionOutcome.Completed(VmResult.Ok(runUntil(0), executed))
            } catch (signal: SuspendSignal) {
                ExecutionOutcome.Suspended(signal.request, signal.span)
            } catch (failure: Failure) {
                ExecutionOutcome.Completed(
                    VmResult.Err(failure.error, failure.span, executed),
                )
            }

        /**
         * Resumes a suspended coroutine by throwing [thrown] at the
         * suspension point (cancellation, awaited failure, closed channel).
         * A surrounding `try`/`catch` in the script observes it.
         */
        fun resumeThrowing(
            thrown: RotValue,
            span: SourceSpan?,
        ): ExecutionOutcome {
            executed = 0
            val failure = Failure(VmError.Thrown(thrown), span, thrown = thrown)
            if (!dispatch(failure, 0)) {
                return ExecutionOutcome.Completed(
                    VmResult.Err(failure.error, failure.span, executed),
                )
            }
            return try {
                ExecutionOutcome.Completed(VmResult.Ok(runUntil(0), executed))
            } catch (signal: SuspendSignal) {
                ExecutionOutcome.Suspended(signal.request, signal.span)
            } catch (next: Failure) {
                ExecutionOutcome.Completed(VmResult.Err(next.error, next.span, executed))
            }
        }

        private fun fail(
            error: VmError,
            span: SourceSpan?,
        ): Nothing = throw Failure(error, span)

        private fun failLimit(
            error: VmError,
            span: SourceSpan?,
        ): Nothing = throw Failure(error, span, catchable = false)

        private fun push(
            value: RotValue,
            span: SourceSpan,
        ) {
            if (stack.size >= limits.maxStackSize) {
                failLimit(VmError.StackLimit(limits.maxStackSize), span)
            }
            stack += value
        }

        private fun pop(span: SourceSpan): RotValue {
            if (stack.isEmpty()) fail(VmError.TypeError("Value stack underflow (compiler bug)"), span)
            return stack.removeAt(stack.size - 1)
        }

        private fun popArguments(count: Int): List<RotValue> {
            val args = stack.subList(stack.size - count, stack.size).toList()
            repeat(count) { stack.removeAt(stack.size - 1) }
            return args
        }

        /** Validates [value] against rich [type], widening Int to Float where needed. */
        private fun convert(
            value: RotValue,
            type: TypeExpr,
            what: String,
            span: SourceSpan,
        ): RotValue {
            val converted =
                convertOrNull(value, type)
                    ?: fail(
                        VmError.TypeError("$what expects ${type.render()}, got ${value.typeName}"),
                        span,
                    )
            return converted
        }

        private fun convertOrNull(
            value: RotValue,
            type: TypeExpr,
        ): RotValue? {
            return when (type) {
                TypeExpr.ANY -> value
                is TypeExpr.Variable -> value
                is TypeExpr.Nullable ->
                    if (value == RotValue.NullValue) value else convertOrNull(value, type.inner)
                is TypeExpr.Union -> {
                    var result: RotValue? = null
                    for (member in type.members) {
                        result = convertOrNull(value, member)
                        if (result != null) break
                    }
                    result
                }
                is TypeExpr.Generic ->
                    when (type.name) {
                        "List" -> {
                            val list = value as? RotValue.ListValue ?: return null
                            val elementType = type.arguments.firstOrNull() ?: TypeExpr.ANY
                            val converted = list.values.map { convertOrNull(it, elementType) ?: return null }
                            RotValue.ListValue(converted)
                        }
                        "Map" -> {
                            val map = value as? RotValue.MapValue ?: return null
                            val valueType = type.arguments.getOrNull(1) ?: TypeExpr.ANY
                            val converted = LinkedHashMap<String, RotValue>()
                            for ((key, entry) in map.entries) {
                                converted[key] = convertOrNull(entry, valueType) ?: return null
                            }
                            RotValue.MapValue(converted)
                        }
                        else -> value
                    }
                is TypeExpr.FunctionType -> if (value is RotValue.FunctionValue) value else null
                is TypeExpr.Named ->
                    when (type.name) {
                        "Any" -> value
                        "Float" ->
                            when (value) {
                                is RotValue.FloatValue -> value
                                is RotValue.IntValue -> RotValue.FloatValue(value.value.toDouble())
                                else -> null
                            }
                        "List" -> if (value is RotValue.ListValue) value else null
                        "Map" -> if (value is RotValue.MapValue) value else null
                        "Function" -> if (value is RotValue.FunctionValue) value else null
                        else ->
                            if (value.typeName == type.name ||
                                (value is RotValue.MapValue && taggedAs(value, type.name)) ||
                                // Enum namespace map (`Kind` itself): its
                                // entries are the tagged values.
                                (
                                    value is RotValue.MapValue &&
                                        value.entries.values.any { entry ->
                                            entry is RotValue.MapValue &&
                                                taggedAs(entry, type.name)
                                        }
                                )
                            ) {
                                value
                            } else {
                                null
                            }
                    }
            }
        }

        /** Runtime `is` test: no widening (1 is Int, not Float). */
        private fun matchesType(
            value: RotValue,
            type: TypeExpr,
        ): Boolean =
            when (type) {
                TypeExpr.ANY -> true
                is TypeExpr.Variable -> true
                is TypeExpr.Nullable ->
                    value == RotValue.NullValue || matchesType(value, type.inner)
                is TypeExpr.Union -> type.members.any { matchesType(value, it) }
                is TypeExpr.Generic ->
                    when (type.name) {
                        "List" ->
                            value is RotValue.ListValue &&
                                value.values.all {
                                    matchesType(it, type.arguments.firstOrNull() ?: TypeExpr.ANY)
                                }
                        "Map" ->
                            value is RotValue.MapValue &&
                                value.entries.values.all {
                                    matchesType(it, type.arguments.getOrNull(1) ?: TypeExpr.ANY)
                                }
                        else -> false
                    }
                is TypeExpr.FunctionType -> value is RotValue.FunctionValue
                is TypeExpr.Named ->
                    when (type.name) {
                        "Any" -> true
                        "List" -> value is RotValue.ListValue
                        "Map" -> value is RotValue.MapValue
                        "Function" -> value is RotValue.FunctionValue
                        else ->
                            value.typeName == type.name ||
                                (value is RotValue.MapValue && taggedAs(value, type.name))
                    }
            }

        /**
         * Data/sealed/enum/object values are tagged maps:
         * `{type: "Circle", ...}` with a `$super` entry naming the sealed
         * parent. `x is Circle` and `x is Shape` both hold.
         */
        private fun taggedAs(
            value: RotValue.MapValue,
            typeName: String,
        ): Boolean {
            val tag = (value.entries["type"] as? RotValue.StringValue)?.value
            val supertype = (value.entries["\$super"] as? RotValue.StringValue)?.value
            return tag == typeName || supertype == typeName || tag == "object:$typeName"
        }

        private fun newFrame(
            function: CompiledFunction,
            args: List<RotValue>,
            span: SourceSpan?,
        ): Frame {
            val locals =
                Array<RotValue>(maxOf(function.localCount, args.size)) {
                    RotValue.UnitValue
                }
            args.forEachIndexed { index, arg ->
                val expected = function.richParameterTypes.getOrElse(index) { TypeExpr.ANY }
                val what = "Parameter ${index + 1} of '${function.name}'"
                locals[index] =
                    if (span != null) {
                        convert(arg, expected, what, span)
                    } else {
                        try {
                            convert(arg, expected, what, ENTRY_SPAN)
                        } catch (failure: Failure) {
                            throw Failure(failure.error, null, failure.thrown, failure.catchable)
                        }
                    }
            }
            return Frame(function, locals, stack.size)
        }

        /**
         * Runs until the frame stack shrinks to [stopDepth], returning that
         * frame's return value. Failures with a handler inside the running
         * range are dispatched; others propagate to the caller (which may be
         * an outer [runUntil] suspended inside a higher-order builtin).
         */
        private fun runUntil(stopDepth: Int): RotValue {
            while (frames.size > stopDepth) {
                val frame = frames.last()
                val function = frame.function
                if (frame.ip >= function.code.size) {
                    fail(
                        VmError.TypeError("Program counter out of bounds in '${function.name}'"),
                        null,
                    )
                }
                val instr = function.code[frame.ip]
                try {
                    frame.ip++
                    executed++
                    if (executed > limits.maxInstructions) {
                        failLimit(VmError.InstructionLimit(limits.maxInstructions), instr.span)
                    }
                    traceHook?.invoke(traceEvent(frame, instr))
                    val returned = executeInstruction(frame, instr)
                    if (returned != null && frames.size == stopDepth) {
                        // RETURN also pushed the value for the normal call
                        // path; an invokeValue caller owns it instead.
                        if (stopDepth > 0 && stack.isNotEmpty()) {
                            stack.removeAt(stack.size - 1)
                        }
                        return returned
                    }
                } catch (failure: Failure) {
                    if (!dispatch(failure, stopDepth)) throw failure
                }
            }
            fail(VmError.TypeError("Execution ended without a return value"), null)
        }

        private fun traceEvent(
            frame: Frame,
            instr: Instr,
        ): TraceEvent {
            val locals = LinkedHashMap<String, RotValue>()
            frame.function.localNames.forEachIndexed { index, name ->
                if (name != null && index < frame.locals.size) {
                    locals[name] = frame.locals[index]
                }
            }
            return TraceEvent(
                functionName = frame.function.name,
                instructionIndex = frame.ip - 1,
                op = instr.op,
                span = instr.span,
                locals = locals,
                stackDepth = stack.size - frame.stackBase,
                callDepth = frames.size,
                instructionsExecuted = executed,
            )
        }

        /**
         * Dispatches a catchable failure to the innermost handler at or above
         * [stopDepth]. Returns false when no such handler exists.
         */
        private fun dispatch(
            failure: Failure,
            stopDepth: Int,
        ): Boolean {
            if (!failure.catchable) return false
            val handlerIndex = handlers.indexOfLast { it.frameIndex >= stopDepth }
            if (handlerIndex < 0) return false
            val handler = handlers[handlerIndex]
            while (handlers.size > handlerIndex) handlers.removeAt(handlers.size - 1)
            while (frames.size > handler.frameIndex + 1) {
                frames.removeAt(frames.size - 1)
            }
            while (stack.size > handler.stackSize) stack.removeAt(stack.size - 1)
            val thrown = failure.thrown ?: errorMap(failure)
            stack += thrown
            frames.last().ip = handler.catchIp
            return true
        }

        private fun errorMap(failure: Failure): RotValue =
            RotValue.MapValue(
                linkedMapOf(
                    "message" to RotValue.StringValue(failure.error.message),
                    "kind" to
                        RotValue.StringValue(
                            failure.error::class.simpleName ?: "Error",
                        ),
                    "line" to RotValue.IntValue((failure.span?.line ?: 0).toLong()),
                    "column" to RotValue.IntValue((failure.span?.column ?: 0).toLong()),
                ),
            )

        /**
         * Named-argument call through a function value: the names resolve
         * against the callee's declared parameter names (lambda/user
         * function parameters minus captures, host/builtin signature
         * names). Every parameter must be supplied, except a builtin's
         * optional trailing parameters; defaults belong to direct calls
         * because a function value does not carry them. Errors are the
         * same typed [VmError]s the checker reports statically when the
         * names are known at compile time.
         */
        private fun invokeValueNamed(
            callee: RotValue,
            arguments: List<RotValue>,
            argumentNames: List<String?>,
            span: SourceSpan,
        ): RotValue {
            val function =
                callee as? RotValue.FunctionValue
                    ?: fail(
                        VmError.TypeError("Value of type ${callee.typeName} is not callable"),
                        span,
                    )
            val name = function.functionName
            val (parameterNames, requiredCount) =
                when {
                    name == "@compose" || name == "@constant" ->
                        listOf("value") to 1
                    name.startsWith("@host:") -> {
                        val signature = host.signature(name.removePrefix("@host:"))
                        val names = signature?.parameters?.map { it.name } ?: emptyList()
                        names to names.size
                    }
                    name.startsWith("@builtin:") -> {
                        val signature = Builtins.signature(name.removePrefix("@builtin:"))
                        (signature?.parameterNames ?: emptyList()) to
                            (signature?.minArgs ?: 0)
                    }
                    else -> {
                        val target =
                            functionByName[name]
                                ?: fail(VmError.UnknownFunction(name), span)
                        val names = target.parameterNames.drop(function.captures.size)
                        names to names.size
                    }
                }
            val resolved = arrayOfNulls<RotValue>(parameterNames.size)
            var positional = 0
            var seenNamed = false
            arguments.forEachIndexed { index, argument ->
                val argName = argumentNames.getOrNull(index)
                if (argName == null) {
                    if (seenNamed) {
                        fail(
                            VmError.TypeError(
                                "Positional argument after named argument in call to '$name'",
                            ),
                            span,
                        )
                    }
                    if (positional >= parameterNames.size) {
                        fail(
                            VmError.ArityMismatch(name, parameterNames.size, arguments.size),
                            span,
                        )
                    }
                    resolved[positional++] = argument
                } else {
                    seenNamed = true
                    val paramIndex = parameterNames.indexOf(argName)
                    when {
                        paramIndex < 0 ->
                            fail(
                                VmError.TypeError(
                                    "Function '$name' has no parameter named '$argName'",
                                ),
                                span,
                            )
                        resolved[paramIndex] != null ->
                            fail(
                                VmError.TypeError(
                                    "Argument '$argName' given twice in call to '$name'",
                                ),
                                span,
                            )
                        else -> resolved[paramIndex] = argument
                    }
                }
            }
            for (index in parameterNames.indices) {
                if (resolved[index] == null) {
                    when {
                        index < requiredCount ->
                            fail(
                                VmError.TypeError(
                                    "Function '$name' is missing argument " +
                                        "'${parameterNames[index]}' (defaults are not " +
                                        "available through a function value; pass it explicitly)",
                                ),
                                span,
                            )
                        (index + 1 until parameterNames.size).any { resolved[it] != null } ->
                            fail(
                                VmError.TypeError(
                                    "Function '$name' cannot omit optional argument " +
                                        "'${parameterNames[index]}' while a later argument is given",
                                ),
                                span,
                            )
                    }
                }
            }
            return invokeValue(callee, resolved.filterNotNull(), span)
        }

        private fun invokeValue(
            callee: RotValue,
            arguments: List<RotValue>,
            span: SourceSpan,
        ): RotValue {
            val function =
                callee as? RotValue.FunctionValue
                    ?: fail(
                        VmError.TypeError("Value of type ${callee.typeName} is not callable"),
                        span,
                    )
            val name = function.functionName
            return when {
                name == "@compose" -> {
                    val outer = function.captures[0]
                    val inner = function.captures[1]
                    val innerResult = invokeValue(inner, arguments, span)
                    invokeValue(outer, listOf(innerResult), span)
                }
                name == "@constant" -> function.captures[0]
                name.startsWith("@host:") -> {
                    val hostName = name.removePrefix("@host:")
                    when (val result = host.call(hostName, arguments)) {
                        is HostResult.Ok -> result.value
                        is HostResult.Err -> fail(VmError.HostFailed(result.error), span)
                    }
                }
                name.startsWith("@builtin:") -> {
                    val builtinName = name.removePrefix("@builtin:")
                    val signature =
                        Builtins.signature(builtinName)
                            ?: fail(VmError.UnknownFunction(builtinName), span)
                    executeBuiltinCall(signature.builtin, arguments, span)
                }
                else -> {
                    val target =
                        functionByName[name]
                            ?: fail(VmError.UnknownFunction(name), span)
                    // Brace lambdas are arity-lenient: an implicit-`it`
                    // lambda called with no argument sees Unit, and a DSL
                    // block that ignores its receiver may be passed one.
                    val adjustedArguments =
                        if (name.startsWith("\$lambda")) {
                            val wanted = target.parameterTypes.size - function.captures.size
                            when {
                                arguments.size < wanted ->
                                    arguments +
                                        List(wanted - arguments.size) {
                                            RotValue.UnitValue
                                        }
                                arguments.size > wanted -> arguments.take(wanted)
                                else -> arguments
                            }
                        } else {
                            arguments
                        }
                    val allArguments = function.captures + adjustedArguments
                    if (allArguments.size != target.parameterTypes.size) {
                        fail(
                            VmError.ArityMismatch(
                                name,
                                target.parameterTypes.size - function.captures.size,
                                arguments.size,
                            ),
                            span,
                        )
                    }
                    if (frames.size >= limits.maxCallDepth) {
                        failLimit(VmError.CallDepthLimit(limits.maxCallDepth), span)
                    }
                    val baseDepth = frames.size
                    val frame = newFrame(target, allArguments, span)

                    @Suppress("UNCHECKED_CAST")
                    val store =
                        (function.captures as? MutableList<RotValue>)
                            ?: function.captures.toMutableList()
                    frames += Frame(target, frame.locals, frame.stackBase, store)
                    runUntil(baseDepth)
                }
            }
        }

        private fun isSuspendCallable(value: RotValue): Boolean {
            val function = value as? RotValue.FunctionValue ?: return false
            if (function.functionName == "@compose") {
                return function.captures.any { isSuspendCallable(it) }
            }
            return functionByName[function.functionName]?.isSuspend == true
        }

        private fun requireScheduler(span: SourceSpan): CoroutineScheduler =
            scheduler
                ?: fail(
                    VmError.TypeError(
                        "Coroutine operation needs a scheduler; the host must run " +
                            "this script through ScriptModule.coroutines and advance it per tick",
                    ),
                    span,
                )

        private fun intOperand(
            value: RotValue,
            what: String,
            span: SourceSpan,
        ): Long =
            (value as? RotValue.IntValue)?.value
                ?: fail(
                    VmError.TypeError("$what expects Int, got ${value.typeName}"),
                    span,
                )

        /** Executes one coroutine bytecode instruction (suspend/spawn/scheduler). */
        @Suppress("LongMethod", "CyclomaticComplexMethod") // exhaustive coroutine opcode dispatch
        private fun executeCoroutineInstruction(instr: Instr) {
            val span = instr.span
            when (instr.op) {
                Op.SUSPEND -> {
                    requireScheduler(span)
                    if (taskId == 0L) {
                        fail(
                            VmError.TypeError(
                                "Suspension point outside a coroutine; call this " +
                                    "from a suspend function launched by the scheduler",
                            ),
                            span,
                        )
                    }
                    val request =
                        when (instr.operand) {
                            0 ->
                                SuspensionRequest.Delay(
                                    intOperand(pop(span), "delayTicks", span),
                                )
                            1 -> SuspensionRequest.Yield
                            2 ->
                                SuspensionRequest.Await(
                                    intOperand(pop(span), "await", span),
                                    asResult = false,
                                )
                            3 ->
                                SuspensionRequest.Await(
                                    intOperand(pop(span), "awaitResult", span),
                                    asResult = true,
                                )
                            4 -> {
                                val list =
                                    pop(span) as? RotValue.ListValue
                                        ?: fail(
                                            VmError.TypeError("joinAll expects a List<Int>"),
                                            span,
                                        )
                                SuspensionRequest.JoinAll(
                                    list.values.map { intOperand(it, "joinAll", span) },
                                )
                            }
                            5 -> {
                                val value = pop(span)
                                val channel = intOperand(pop(span), "send", span)
                                SuspensionRequest.Send(channel, value)
                            }
                            else ->
                                SuspensionRequest.Receive(
                                    intOperand(pop(span), "receive", span),
                                )
                        }
                    throw SuspendSignal(request, span)
                }
                Op.SPAWN_COROUTINE -> {
                    val active = requireScheduler(span)
                    val closure = pop(span)
                    val kind =
                        when (instr.operand) {
                            0 -> CoroutineKind.LAUNCH
                            1 -> CoroutineKind.ASYNC
                            else -> CoroutineKind.SUPERVISOR
                        }
                    push(
                        RotValue.IntValue(active.spawnClosure(closure, taskId, kind)),
                        span,
                    )
                }
                Op.SPAWN_AWAIT -> {
                    val active = requireScheduler(span)
                    if (taskId == 0L) {
                        fail(
                            VmError.TypeError(
                                "coroutineScope/withTimeout need a suspend context",
                            ),
                            span,
                        )
                    }
                    val closure = pop(span)
                    val deadline =
                        if (instr.operand == 1) {
                            intOperand(pop(span), "withTimeout", span)
                        } else {
                            null
                        }
                    val child =
                        active.spawnClosure(closure, taskId, CoroutineKind.ASYNC)
                    throw SuspendSignal(
                        SuspensionRequest.Await(child, asResult = false, deadlineTicks = deadline),
                        span,
                    )
                }
                Op.SCHEDULER_CALL -> {
                    val reply =
                        when (instr.operand) {
                            0 -> {
                                val active = requireScheduler(span)
                                SchedulerReply.Value(
                                    RotValue.BoolValue(
                                        active.cancelFromScript(
                                            intOperand(pop(span), "cancelTask", span),
                                        ),
                                    ),
                                )
                            }
                            1 -> SchedulerReply.Value(RotValue.IntValue(taskId))
                            2 -> {
                                val active = requireScheduler(span)
                                SchedulerReply.Value(
                                    RotValue.StringValue(
                                        active.stateName(
                                            intOperand(pop(span), "taskState", span),
                                        ),
                                    ),
                                )
                            }
                            3 ->
                                requireScheduler(span)
                                    .newChannel(intOperand(pop(span), "channel", span))
                            4 ->
                                requireScheduler(span)
                                    .closeChannel(intOperand(pop(span), "closeChannel", span))
                            5 -> {
                                val value = pop(span)
                                val channel = intOperand(pop(span), "trySend", span)
                                requireScheduler(span).trySend(channel, value)
                            }
                            else ->
                                requireScheduler(span)
                                    .tryReceive(intOperand(pop(span), "tryReceive", span))
                        }
                    when (reply) {
                        is SchedulerReply.Value -> push(reply.value, span)
                        is SchedulerReply.Error -> fail(VmError.TypeError(reply.message), span)
                    }
                }
                else -> fail(VmError.TypeError("Not a coroutine instruction"), span)
            }
        }

        private fun executeBuiltinCall(
            builtin: Builtin,
            args: List<RotValue>,
            span: SourceSpan,
        ): RotValue {
            if (!Builtins.isHigherOrder(builtin)) {
                return try {
                    executeBuiltin(builtin, args, output)
                } catch (failure: BuiltinFailure) {
                    if (builtin == Builtin.ERROR) {
                        throw Failure(
                            VmError.Thrown(args[0]),
                            span,
                            thrown = args[0],
                        )
                    }
                    fail(VmError.TypeError(failure.message ?: "Builtin failed"), span)
                }
            }

            // A suspend callable cannot run inside a higher-order builtin:
            // the builtin's Kotlin loop state would not survive suspension.
            // The checker rejects this statically; this guards Any-typed code.
            for (arg in args) {
                if (isSuspendCallable(arg)) {
                    fail(
                        VmError.TypeError(
                            "A suspend function cannot be passed to a higher-order " +
                                "builtin; launch it and await the task instead",
                        ),
                        span,
                    )
                }
            }

            fun listArg(index: Int): List<RotValue> =
                (args[index] as? RotValue.ListValue)?.values
                    ?: fail(
                        VmError.TypeError(
                            "Builtin expects a List, got ${args[index].typeName}",
                        ),
                        span,
                    )

            fun predicate(
                index: Int,
                value: RotValue,
            ): Boolean {
                val result = invokeValue(args[index], listOf(value), span)
                return (result as? RotValue.BoolValue)?.value
                    ?: fail(
                        VmError.TypeError(
                            "Predicate must return Bool, got ${result.typeName}",
                        ),
                        span,
                    )
            }
            return when (builtin) {
                Builtin.MAP_FN ->
                    RotValue.ListValue(
                        listArg(0).map { invokeValue(args[1], listOf(it), span) },
                    )
                Builtin.FILTER ->
                    RotValue.ListValue(
                        listArg(0).filter { predicate(1, it) },
                    )
                Builtin.REDUCE -> {
                    var accumulator = args[1]
                    for (value in listArg(0)) {
                        accumulator = invokeValue(args[2], listOf(accumulator, value), span)
                    }
                    accumulator
                }
                Builtin.ANY_FN -> RotValue.BoolValue(listArg(0).any { predicate(1, it) })
                Builtin.ALL_FN -> RotValue.BoolValue(listArg(0).all { predicate(1, it) })
                Builtin.FIND ->
                    listArg(0).firstOrNull { predicate(1, it) }
                        ?: RotValue.NullValue
                Builtin.FIND_INDEX ->
                    RotValue.IntValue(
                        listArg(0).indexOfFirst { predicate(1, it) }.toLong(),
                    )
                Builtin.COUNT_WHERE ->
                    RotValue.IntValue(
                        listArg(0).count { predicate(1, it) }.toLong(),
                    )
                Builtin.FOR_EACH -> {
                    for (value in listArg(0)) invokeValue(args[1], listOf(value), span)
                    RotValue.UnitValue
                }
                Builtin.SORT_BY -> {
                    val decorated =
                        listArg(0).map { value ->
                            invokeValue(args[1], listOf(value), span) to value
                        }
                    RotValue.ListValue(
                        decorated
                            .sortedWith { a, b -> RotValues.compare(a.first, b.first) }
                            .map { it.second },
                    )
                }
                Builtin.APPLY -> {
                    val arguments =
                        (args[1] as? RotValue.ListValue)?.values
                            ?: fail(
                                VmError.TypeError(
                                    "Builtin 'apply' expects an argument List, got ${args[1].typeName}",
                                ),
                                span,
                            )
                    invokeValue(args[0], arguments, span)
                }
                Builtin.COMPOSE -> RotValue.FunctionValue("@compose", listOf(args[0], args[1]))
                Builtin.CONSTANT_FN -> RotValue.FunctionValue("@constant", listOf(args[0]))
                else -> fail(VmError.TypeError("Builtin is not higher-order"), span)
            }
        }

        /** Executes one instruction; returns the frame result on RETURN, else null. */
        private fun executeInstruction(
            frame: Frame,
            instr: Instr,
        ): RotValue? {
            val function = frame.function
            when (instr.op) {
                Op.CONSTANT -> push(function.constants[instr.operand], instr.span)
                Op.LOAD_GLOBAL -> {
                    val value =
                        globals.values[instr.operand]
                            ?: fail(
                                VmError.UninitializedGlobal(module.globals[instr.operand].name),
                                instr.span,
                            )
                    push(value, instr.span)
                }
                Op.STORE_GLOBAL -> {
                    val type = function.typePool.getOrElse(instr.operand2) { TypeExpr.ANY }
                    globals.values[instr.operand] =
                        convert(pop(instr.span), type, "Global assignment", instr.span)
                }
                Op.INIT_GLOBAL -> {
                    val type = function.typePool.getOrElse(instr.operand2) { TypeExpr.ANY }
                    val value = convert(pop(instr.span), type, "Global initializer", instr.span)
                    if (instr.operand !in preservedGlobals) {
                        globals.values[instr.operand] = value
                    }
                }
                Op.LOAD_LOCAL -> push(frame.locals[instr.operand], instr.span)
                Op.STORE_LOCAL -> {
                    val type = function.typePool.getOrElse(instr.operand2) { TypeExpr.ANY }
                    val value = convert(pop(instr.span), type, "Variable assignment", instr.span)
                    frame.locals[instr.operand] = value
                    val store = frame.captureStore
                    if (store != null &&
                        instr.operand < function.captureCount &&
                        instr.operand < store.size
                    ) {
                        store[instr.operand] = value
                    }
                }
                Op.POP -> pop(instr.span)
                Op.DUP ->
                    push(
                        stack.lastOrNull() ?: fail(VmError.TypeError("Stack underflow"), instr.span),
                        instr.span,
                    )
                Op.SWAP -> {
                    val a = pop(instr.span)
                    val b = pop(instr.span)
                    push(a, instr.span)
                    push(b, instr.span)
                }
                Op.ASSERT_BOOL -> {
                    val value = stack.lastOrNull()
                    if (value !is RotValue.BoolValue) {
                        fail(
                            VmError.TypeError(
                                "Logical operator expects Bool, got ${value?.typeName ?: "nothing"}",
                            ),
                            instr.span,
                        )
                    }
                }
                Op.ADD, Op.SUB, Op.MUL, Op.DIV, Op.MOD, Op.POW,
                Op.BIT_AND, Op.BIT_OR, Op.BIT_XOR, Op.SHL, Op.SHR,
                -> {
                    val right = pop(instr.span)
                    val left = pop(instr.span)
                    push(arithmetic(instr.op, left, right, instr.span), instr.span)
                }
                Op.NEG -> push(negate(pop(instr.span), instr.span), instr.span)
                Op.NOT -> {
                    val value = pop(instr.span)
                    if (value !is RotValue.BoolValue) {
                        fail(VmError.TypeError("'!' expects Bool, got ${value.typeName}"), instr.span)
                    }
                    push(RotValue.BoolValue(!value.value), instr.span)
                }
                Op.BIT_NOT -> {
                    val value = pop(instr.span)
                    if (value !is RotValue.IntValue) {
                        fail(VmError.TypeError("'~' expects Int, got ${value.typeName}"), instr.span)
                    }
                    push(RotValue.IntValue(value.value.inv()), instr.span)
                }
                Op.EQ, Op.NE -> {
                    val right = pop(instr.span)
                    val left = pop(instr.span)
                    val equal = RotValues.deepEquals(left, right)
                    push(RotValue.BoolValue(if (instr.op == Op.EQ) equal else !equal), instr.span)
                }
                Op.LT, Op.LE, Op.GT, Op.GE -> {
                    val right = pop(instr.span)
                    val left = pop(instr.span)
                    push(RotValue.BoolValue(compare(instr.op, left, right, instr.span)), instr.span)
                }
                Op.IN_OP -> {
                    val container = pop(instr.span)
                    val needle = pop(instr.span)
                    push(RotValue.BoolValue(contains(container, needle, instr.span)), instr.span)
                }
                Op.IS_NULL -> {
                    val value = pop(instr.span)
                    push(RotValue.BoolValue(value == RotValue.NullValue), instr.span)
                }
                Op.TYPE_TEST -> {
                    val type = function.typePool.getOrElse(instr.operand) { TypeExpr.ANY }
                    push(RotValue.BoolValue(matchesType(pop(instr.span), type)), instr.span)
                }
                Op.JUMP -> frame.ip = instr.operand
                Op.JUMP_IF_FALSE, Op.JUMP_IF_TRUE -> {
                    val value = pop(instr.span)
                    if (value !is RotValue.BoolValue) {
                        fail(
                            VmError.TypeError("Condition must be Bool, got ${value.typeName}"),
                            instr.span,
                        )
                    }
                    val take = if (instr.op == Op.JUMP_IF_FALSE) !value.value else value.value
                    if (take) frame.ip = instr.operand
                }
                Op.CALL_USER -> {
                    if (frames.size >= limits.maxCallDepth) {
                        failLimit(VmError.CallDepthLimit(limits.maxCallDepth), instr.span)
                    }
                    val callee = module.functions[instr.operand]
                    val args = popArguments(instr.operand2)
                    frames += newFrame(callee, args, instr.span)
                }
                Op.TAIL_CALL -> {
                    val callee = module.functions[instr.operand]
                    val args = popArguments(instr.operand2)
                    val stackBase = frame.stackBase
                    // Drop handlers belonging to the replaced frame.
                    handlers.removeAll { it.frameIndex == frames.size - 1 }
                    frames.removeAt(frames.size - 1)
                    while (stack.size > stackBase) stack.removeAt(stack.size - 1)
                    val replacement = newFrame(callee, args, instr.span)
                    frames += Frame(callee, replacement.locals, stackBase)
                }
                Op.CALL_HOST -> {
                    val name = (function.constants[instr.operand] as RotValue.StringValue).value
                    val args = popArguments(instr.operand2)
                    when (val result = host.call(name, args)) {
                        is HostResult.Ok -> push(result.value, instr.span)
                        is HostResult.Err -> fail(VmError.HostFailed(result.error), instr.span)
                    }
                }
                Op.CALL_BUILTIN -> {
                    val builtin = Builtin.entries[instr.operand]
                    val args = popArguments(instr.operand2)
                    push(executeBuiltinCall(builtin, args, instr.span), instr.span)
                }
                Op.MAKE_CLOSURE -> {
                    val captures = ArrayList(popArguments(instr.operand2))
                    val target = module.functions[instr.operand]
                    push(RotValue.FunctionValue(target.name, captures), instr.span)
                }
                Op.MAKE_HOST_CLOSURE -> {
                    val name = (function.constants[instr.operand] as RotValue.StringValue).value
                    push(RotValue.FunctionValue("@host:$name", emptyList()), instr.span)
                }
                Op.MAKE_BUILTIN_CLOSURE -> {
                    val builtin = Builtin.entries[instr.operand]
                    val signature = Builtins.signatures.first { it.builtin == builtin }
                    push(
                        RotValue.FunctionValue("@builtin:${signature.name}", emptyList()),
                        instr.span,
                    )
                }
                Op.CALL_VALUE -> {
                    val args = popArguments(instr.operand)
                    val callee = pop(instr.span)
                    push(invokeValue(callee, args, instr.span), instr.span)
                }
                Op.CALL_VALUE_NAMED -> {
                    val args = popArguments(instr.operand)
                    val callee = pop(instr.span)
                    val encoded =
                        (function.constants[instr.operand2] as RotValue.StringValue).value
                    val names =
                        encoded.split(",").map { it.ifEmpty { null } }
                    push(invokeValueNamed(callee, args, names, instr.span), instr.span)
                }
                Op.SETUP_HANDLER -> handlers += Handler(frames.size - 1, instr.operand, stack.size)
                Op.POP_HANDLER -> {
                    if (handlers.isNotEmpty()) handlers.removeAt(handlers.size - 1)
                }
                Op.THROW -> {
                    val value = pop(instr.span)
                    throw Failure(VmError.Thrown(value), instr.span, thrown = value)
                }
                Op.YIELD -> {
                    frame.yielded += pop(instr.span)
                }
                Op.RETURN -> {
                    val raw = pop(instr.span)
                    val value =
                        if (function.isGenerator) {
                            convert(
                                RotValue.ListValue(frame.yielded.toList()),
                                function.richReturnType,
                                "Return of '${function.name}'",
                                instr.span,
                            )
                        } else {
                            convert(raw, function.richReturnType, "Return of '${function.name}'", instr.span)
                        }
                    handlers.removeAll { it.frameIndex == frames.size - 1 }
                    frames.removeAt(frames.size - 1)
                    while (stack.size > frame.stackBase) stack.removeAt(stack.size - 1)
                    if (frames.isEmpty()) return value
                    push(value, instr.span)
                    return value
                }
                Op.BUILD_LIST -> {
                    val elements = popArguments(instr.operand)
                    push(RotValue.ListValue(elements), instr.span)
                }
                Op.LIST_APPEND -> {
                    val element = pop(instr.span)
                    val list =
                        pop(instr.span) as? RotValue.ListValue
                            ?: fail(VmError.TypeError("Spread append expects a List"), instr.span)
                    push(RotValue.ListValue(list.values + element), instr.span)
                }
                Op.LIST_CONCAT -> {
                    val right =
                        pop(instr.span) as? RotValue.ListValue
                            ?: fail(
                                VmError.TypeError("Spread element must be a List"),
                                instr.span,
                            )
                    val left =
                        pop(instr.span) as? RotValue.ListValue
                            ?: fail(VmError.TypeError("Spread append expects a List"), instr.span)
                    push(RotValue.ListValue(left.values + right.values), instr.span)
                }
                Op.BUILD_MAP -> {
                    val pairs = popArguments(instr.operand * 2)
                    val entries = LinkedHashMap<String, RotValue>()
                    var i = 0
                    while (i < pairs.size) {
                        val key =
                            pairs[i] as? RotValue.StringValue
                                ?: fail(
                                    VmError.TypeError(
                                        "Map key must be String, got ${pairs[i].typeName}",
                                    ),
                                    instr.span,
                                )
                        entries[key.value] = pairs[i + 1]
                        i += 2
                    }
                    push(RotValue.MapValue(entries), instr.span)
                }
                Op.MAP_MERGE -> {
                    val right =
                        pop(instr.span) as? RotValue.MapValue
                            ?: fail(VmError.TypeError("Spread entry must be a Map"), instr.span)
                    val left =
                        pop(instr.span) as? RotValue.MapValue
                            ?: fail(VmError.TypeError("Map merge expects a Map"), instr.span)
                    push(RotValue.MapValue(left.entries + right.entries), instr.span)
                }
                Op.BUILD_RANGE, Op.BUILD_RANGE_EXCLUSIVE -> {
                    val end = pop(instr.span)
                    val start = pop(instr.span)
                    if (start !is RotValue.IntValue || end !is RotValue.IntValue) {
                        fail(
                            VmError.TypeError(
                                "Range bounds must be Int, got ${start.typeName}..${end.typeName}",
                            ),
                            instr.span,
                        )
                    }
                    val inclusive = instr.op == Op.BUILD_RANGE
                    val size =
                        when {
                            inclusive && end.value >= start.value -> end.value - start.value + 1
                            !inclusive && end.value > start.value -> end.value - start.value
                            else -> 0
                        }
                    if (size > limits.maxRangeSize) {
                        fail(VmError.RangeTooLarge(size, limits.maxRangeSize), instr.span)
                    }
                    val values = (0 until size).map { RotValue.IntValue(start.value + it) }
                    push(RotValue.ListValue(values), instr.span)
                }
                Op.INDEX -> {
                    val index = pop(instr.span)
                    val target = pop(instr.span)
                    push(indexValue(target, index, instr.span), instr.span)
                }
                Op.INDEX_SET -> {
                    val value = pop(instr.span)
                    val index = pop(instr.span)
                    val target = pop(instr.span)
                    push(indexSetValue(target, index, value, instr.span), instr.span)
                }
                Op.LIST_SIZE -> {
                    val target = pop(instr.span)
                    if (target !is RotValue.ListValue) {
                        fail(
                            VmError.TypeError("'for' expects a List, got ${target.typeName}"),
                            instr.span,
                        )
                    }
                    push(RotValue.IntValue(target.values.size.toLong()), instr.span)
                }
                Op.ITERABLE_LIST -> {
                    val target = pop(instr.span)
                    push(
                        when (target) {
                            is RotValue.ListValue -> target
                            is RotValue.MapValue ->
                                RotValue.ListValue(
                                    target.entries.keys.map { RotValue.StringValue(it) },
                                )
                            is RotValue.StringValue ->
                                RotValue.ListValue(
                                    target.value.map { RotValue.StringValue(it.toString()) },
                                )
                            else ->
                                fail(
                                    VmError.TypeError(
                                        "'for' expects a List, Map or String, got ${target.typeName}",
                                    ),
                                    instr.span,
                                )
                        },
                        instr.span,
                    )
                }
                Op.FIELD -> {
                    val name = (function.constants[instr.operand] as RotValue.StringValue).value
                    push(fieldValue(pop(instr.span), name, instr.span), instr.span)
                }
                Op.SUSPEND, Op.SPAWN_COROUTINE, Op.SPAWN_AWAIT, Op.SCHEDULER_CALL ->
                    executeCoroutineInstruction(instr)
            }
            return null
        }

        private fun contains(
            container: RotValue,
            needle: RotValue,
            span: SourceSpan,
        ): Boolean =
            when (container) {
                is RotValue.ListValue -> container.values.any { RotValues.deepEquals(it, needle) }
                is RotValue.MapValue -> {
                    val key =
                        needle as? RotValue.StringValue
                            ?: fail(
                                VmError.TypeError(
                                    "Map membership key must be String, got ${needle.typeName}",
                                ),
                                span,
                            )
                    key.value in container.entries
                }
                is RotValue.StringValue -> {
                    val text =
                        needle as? RotValue.StringValue
                            ?: fail(
                                VmError.TypeError(
                                    "String membership expects a String, got ${needle.typeName}",
                                ),
                                span,
                            )
                    text.value in container.value
                }
                else ->
                    fail(
                        VmError.TypeError(
                            "Right side of 'in' must be a List, Map or String, got ${container.typeName}",
                        ),
                        span,
                    )
            }

        private fun arithmetic(
            op: Op,
            left: RotValue,
            right: RotValue,
            span: SourceSpan,
        ): RotValue {
            if (op == Op.ADD) {
                when {
                    left is RotValue.StringValue || right is RotValue.StringValue ->
                        return RotValue.StringValue(stringify(left) + stringify(right))
                    left is RotValue.ListValue && right is RotValue.ListValue ->
                        return RotValue.ListValue(left.values + right.values)
                    left is RotValue.MapValue && right is RotValue.MapValue ->
                        return RotValue.MapValue(left.entries + right.entries)
                }
            }
            val symbol =
                when (op) {
                    Op.ADD -> "+"
                    Op.SUB -> "-"
                    Op.MUL -> "*"
                    Op.DIV -> "/"
                    Op.MOD -> "%"
                    Op.POW -> "**"
                    Op.BIT_AND -> "&"
                    Op.BIT_OR -> "|"
                    Op.BIT_XOR -> "^"
                    Op.SHL -> "<<"
                    Op.SHR -> ">>"
                    else -> "?"
                }
            if (op == Op.BIT_AND ||
                op == Op.BIT_OR ||
                op == Op.BIT_XOR ||
                op == Op.SHL ||
                op == Op.SHR
            ) {
                if (left !is RotValue.IntValue || right !is RotValue.IntValue) {
                    fail(
                        VmError.TypeError(
                            "Operator '$symbol' expects Int operands, got " +
                                "${left.typeName} and ${right.typeName}",
                        ),
                        span,
                    )
                }
                val a = left.value
                val b = right.value
                return RotValue.IntValue(
                    when (op) {
                        Op.BIT_AND -> a and b
                        Op.BIT_OR -> a or b
                        Op.BIT_XOR -> a xor b
                        Op.SHL -> a shl (b.toInt() and 63)
                        else -> a shr (b.toInt() and 63)
                    },
                )
            }
            if (left is RotValue.IntValue && right is RotValue.IntValue) {
                val a = left.value
                val b = right.value
                return try {
                    RotValue.IntValue(
                        when (op) {
                            Op.ADD -> Math.addExact(a, b)
                            Op.SUB -> Math.subtractExact(a, b)
                            Op.MUL -> Math.multiplyExact(a, b)
                            Op.DIV -> {
                                if (b == 0L) throw Failure(VmError.DivisionByZero(symbol), span)
                                if (a == Long.MIN_VALUE && b == -1L) {
                                    throw Failure(VmError.ArithmeticOverflow(symbol), span)
                                }
                                a / b
                            }
                            Op.MOD -> {
                                if (b == 0L) throw Failure(VmError.DivisionByZero(symbol), span)
                                a % b
                            }
                            Op.POW -> intPow(a, b, span)
                            else -> error("unreachable")
                        },
                    )
                } catch (overflow: ArithmeticException) {
                    throw Failure(VmError.ArithmeticOverflow(symbol), span)
                }
            }
            val a = numericOrFail(left, symbol, span)
            val b = numericOrFail(right, symbol, span)
            if ((op == Op.DIV || op == Op.MOD) && b == 0.0) {
                throw Failure(VmError.DivisionByZero(symbol), span)
            }
            return RotValue.FloatValue(
                when (op) {
                    Op.ADD -> a + b
                    Op.SUB -> a - b
                    Op.MUL -> a * b
                    Op.DIV -> a / b
                    Op.MOD -> a % b
                    Op.POW -> a.pow(b)
                    else -> error("unreachable")
                },
            )
        }

        private fun intPow(
            base: Long,
            exponent: Long,
            span: SourceSpan,
        ): Long {
            if (exponent < 0) {
                throw Failure(
                    VmError.TypeError("Negative Int exponent in '**'; use float power"),
                    span,
                )
            }
            var result = 1L
            var factor = base
            var remaining = exponent
            while (remaining > 0) {
                if (remaining and 1L == 1L) result = Math.multiplyExact(result, factor)
                remaining = remaining shr 1
                if (remaining > 0) factor = Math.multiplyExact(factor, factor)
            }
            return result
        }

        private fun numericOrFail(
            value: RotValue,
            symbol: String,
            span: SourceSpan,
        ): Double =
            when (value) {
                is RotValue.IntValue -> value.value.toDouble()
                is RotValue.FloatValue -> value.value
                else -> throw Failure(
                    VmError.TypeError("Operator '$symbol' expects numbers, got ${value.typeName}"),
                    span,
                )
            }

        private fun negate(
            value: RotValue,
            span: SourceSpan,
        ): RotValue =
            when (value) {
                is RotValue.IntValue ->
                    if (value.value == Long.MIN_VALUE) {
                        throw Failure(VmError.ArithmeticOverflow("unary -"), span)
                    } else {
                        RotValue.IntValue(-value.value)
                    }
                is RotValue.FloatValue -> RotValue.FloatValue(-value.value)
                else -> throw Failure(
                    VmError.TypeError("Unary '-' expects a number, got ${value.typeName}"),
                    span,
                )
            }

        private fun compare(
            op: Op,
            left: RotValue,
            right: RotValue,
            span: SourceSpan,
        ): Boolean {
            val ordering: Int =
                when {
                    (left is RotValue.IntValue || left is RotValue.FloatValue) &&
                        (right is RotValue.IntValue || right is RotValue.FloatValue) ->
                        numericOrFail(left, "<", span).compareTo(numericOrFail(right, "<", span))
                    left is RotValue.StringValue && right is RotValue.StringValue ->
                        left.value.compareTo(right.value)
                    else -> throw Failure(
                        VmError.TypeError("Cannot order ${left.typeName} against ${right.typeName}"),
                        span,
                    )
                }
            return when (op) {
                Op.LT -> ordering < 0
                Op.LE -> ordering <= 0
                Op.GT -> ordering > 0
                else -> ordering >= 0
            }
        }

        private fun indexValue(
            target: RotValue,
            index: RotValue,
            span: SourceSpan,
        ): RotValue =
            when (target) {
                is RotValue.ListValue -> {
                    val i = intIndex(index, span)
                    if (i < 0 || i >= target.values.size) {
                        throw Failure(VmError.IndexOutOfBounds(i, target.values.size), span)
                    }
                    target.values[i.toInt()]
                }
                is RotValue.StringValue -> {
                    val i = intIndex(index, span)
                    if (i < 0 || i >= target.value.length) {
                        throw Failure(VmError.IndexOutOfBounds(i, target.value.length), span)
                    }
                    RotValue.StringValue(target.value[i.toInt()].toString())
                }
                is RotValue.MapValue -> {
                    val key =
                        index as? RotValue.StringValue
                            ?: throw Failure(
                                VmError.TypeError("Map key must be String, got ${index.typeName}"),
                                span,
                            )
                    target.entries[key.value] ?: RotValue.NullValue
                }
                else -> throw Failure(
                    VmError.TypeError(
                        "Indexing expects a List, Map or String, got ${target.typeName}",
                    ),
                    span,
                )
            }

        private fun intIndex(
            index: RotValue,
            span: SourceSpan,
        ): Long =
            (index as? RotValue.IntValue)?.value
                ?: throw Failure(
                    VmError.TypeError("Index must be Int, got ${index.typeName}"),
                    span,
                )

        private fun indexSetValue(
            target: RotValue,
            index: RotValue,
            value: RotValue,
            span: SourceSpan,
        ): RotValue =
            when (target) {
                is RotValue.ListValue -> {
                    val i = intIndex(index, span)
                    if (i < 0 || i >= target.values.size) {
                        throw Failure(VmError.IndexOutOfBounds(i, target.values.size), span)
                    }
                    RotValue.ListValue(
                        target.values.mapIndexed { position, existing ->
                            if (position.toLong() == i) value else existing
                        },
                    )
                }
                is RotValue.MapValue -> {
                    val key =
                        index as? RotValue.StringValue
                            ?: throw Failure(
                                VmError.TypeError("Map key must be String, got ${index.typeName}"),
                                span,
                            )
                    RotValue.MapValue(target.entries + (key.value to value))
                }
                else -> throw Failure(
                    VmError.TypeError(
                        "Index assignment expects a List or Map, got ${target.typeName}",
                    ),
                    span,
                )
            }

        private fun fieldValue(
            target: RotValue,
            name: String,
            span: SourceSpan,
        ): RotValue =
            when (name) {
                "length", "size" ->
                    when (target) {
                        is RotValue.StringValue -> RotValue.IntValue(target.value.length.toLong())
                        is RotValue.ListValue -> RotValue.IntValue(target.values.size.toLong())
                        // A tagged map's own `size`/`length` field wins.
                        is RotValue.MapValue ->
                            target.entries[name]
                                ?: RotValue.IntValue(target.entries.size.toLong())
                        else -> throw Failure(
                            VmError.TypeError(
                                "Field '$name' needs a String, List or Map, got ${target.typeName}",
                            ),
                            span,
                        )
                    }
                "isEmpty" ->
                    when (target) {
                        is RotValue.StringValue -> RotValue.BoolValue(target.value.isEmpty())
                        is RotValue.ListValue -> RotValue.BoolValue(target.values.isEmpty())
                        is RotValue.MapValue ->
                            target.entries[name]
                                ?: RotValue.BoolValue(target.entries.isEmpty())
                        else -> throw Failure(
                            VmError.TypeError(
                                "Field 'isEmpty' needs a String, List or Map, got ${target.typeName}",
                            ),
                            span,
                        )
                    }
                else ->
                    when (target) {
                        is RotValue.MapValue -> target.entries[name] ?: RotValue.NullValue
                        else -> throw Failure(
                            VmError.TypeError(
                                "Unknown field '$name' on ${target.typeName} " +
                                    "(supported: length, size, isEmpty; maps allow any key)",
                            ),
                            span,
                        )
                    }
            }
    }

    private companion object {
        val ENTRY_SPAN: SourceSpan = SourceSpan(0, 0, 0, 0)
    }
}
