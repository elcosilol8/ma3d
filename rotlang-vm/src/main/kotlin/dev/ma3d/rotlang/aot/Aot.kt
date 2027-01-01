package dev.ma3d.rotlang.aot

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.HostSignature
import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.vm.CompileOptions
import dev.ma3d.rotlang.vm.CompileResult
import dev.ma3d.rotlang.vm.LinkResult
import dev.ma3d.rotlang.vm.LinkedModuleInfo
import dev.ma3d.rotlang.vm.ModuleLinker
import dev.ma3d.rotlang.vm.ModuleSource
import dev.ma3d.rotlang.vm.ParseResult
import dev.ma3d.rotlang.vm.Program
import dev.ma3d.rotlang.vm.Rotlang
import dev.ma3d.rotlang.vm.SourceSpan

/**
 * Rotlang AOT backend: Rotlang -> Rust -> native library (ADR-0013, Rust
 * variant chosen over C for memory safety: no manual GC, no use-after-free,
 * no data races in generated code).
 *
 * Coexistence model (unchanged from the ADR):
 * - Development: bytecode VM with hot reload (fast iteration).
 * - Standard export: Rotlang bytecode + runtime.
 * - Optional AOT export: this backend emits one self-contained Rust file
 *   (runtime embedded, `std` only, no crates) that `rustc`/`cargo` compiles
 *   to a binary or to a `.so` / `.dll` / `.dylib` per platform in CI.
 *
 * ## Supported subset (verified by the execution tests when a Rust toolchain
 * is present; generation is always tested)
 * - Top-level `val`/`var` globals and initializer statements.
 * - `fun` declarations: recursion, mutual recursion, hoisting, default
 *   parameters, named arguments on direct calls, extension/infix/operator
 *   functions (the parser already desugars their call sites to plain calls).
 * - `val`/`var`, assignment, compound assignment (parser-desugared),
 *   `if`/`else`, `while`, `do`/`while`, `for` over List/Map keys/String/
 *   range, `break`, `continue`, `return`, blocks.
 * - Arithmetic with VM semantics: checked Int overflow, Int division by
 *   zero, negative-exponent Int `**`, bitwise ops, `in`, comparisons,
 *   short-circuit `&&`/`||` with Bool operands, string/list/map `+`.
 * - Strings: literals, templates (parser-desugared to concatenation),
 *   indexing, and the string builtins listed in [RotlangAot.supportedBuiltins].
 * - Lists and maps: literals, spread, indexing, fields (`length`/`size`/
 *   `isEmpty` plus map keys), index/field assignment with the VM's
 *   copy-on-write value semantics, ranges, equality by content.
 * - Closures: brace and `fn` lambdas, implicit `it`/`this`, capture of
 *   enclosing locals by shared cell (mutations are visible across calls,
 *   matching the VM counter example), higher-order builtins
 *   (`map`/`filter`/`reduce`/`any`/`all`/`find`/`sortBy`/...).
 * - `match`/`when` expressions and statements: literal, range, wildcard,
 *   binding, type and or-patterns, guards.
 * - `try`/`catch`/`throw`, ternary, Elvis `?:`, safe field/index `?.`,
 *   `is` type tests, `null`.
 * - Data/sealed/enum/object declarations only insofar as the parser
 *   desugars them to tagged maps plus generated `__rot_` functions/globals;
 *   that path is generated but not yet execution-verified (see warnings).
 * - Generators (`yield`): the VM collects eagerly into a list, and the
 *   generated Rust does the same, including `yield` inside `try`/`match`.
 * - Suspend functions/lambdas and the coroutine intrinsics: each
 *   suspend unit lowers to an explicit state machine (frame + step
 *   function) driven by a Rust port of the VM's deterministic tick
 *   scheduler (structured concurrency, cancellation, channels,
 *   `withTimeout`, typed result maps). Binaries drain the scheduler
 *   after the initializer/main; libraries expose
 *   `ma3d_rot_advance`/`ma3d_rot_run_until_idle` so the host owns time,
 *   exactly like `ScriptModule.advanceCoroutines` on the VM.
 * - Named arguments on every call kind (direct, closure value, host,
 *   builtin, coroutine intrinsic), resolved against the declared
 *   parameter names the checker uses.
 * - `import` through [RotlangAot.generateLinked]: the module linker
 *   merges the graph (mangled names, dependency-ordered initializers)
 *   before codegen, so multi-file games export as one Rust file.
 * - Function values through the host bridge as handles: script
 *   closures reach the host callable via
 *   [AotNativeLibrary.callFunction], and Kotlin callbacks enter the
 *   script as callable values (see [AotCallbackRegistry]).
 * - The `jsonParse`/`jsonStringify` and `regexMatch`/`regexFind`/
 *   `regexReplace` builtins, via a JSON reader/writer and a Thompson-NFA
 *   regex engine embedded in the Rust runtime mirroring `RotJson` /
 *   `RotRegex` semantics (step budget included).
 *
 * ## Not supported yet (reported as diagnostics, never silently miscompiled)
 * - An `import` that reaches codegen unlinked (use
 *   [RotlangAot.generateLinked]), and break/continue crossing a
 *   match expression inside a suspend function.
 *
 * ## Trade-offs
 * - **Memory / GC**: values are a tagged enum; heap payloads (strings,
 *   lists, maps, closures) are `Rc`-shared and immutable, captured locals
 *   are `Rc<RefCell<Value>>` cells. There is no tracing GC and no cycle
 *   collector: a closure that captures a cell which (transitively) holds
 *   the closure leaks until process exit. That is the documented price of
 *   `Rc`; `Arc` was rejected for the prototype because generated code is
 *   single-threaded (globals are `thread_local!`), and a tracing GC is a
 *   later stage if profiling shows leaks matter. No `unsafe` is emitted
 *   except the `extern "C"` FFI shim, which only copies bytes into caller
 *   buffers.
 * - **Strings**: UTF-8 `Rc<str>`. `len`/indexing/`charAt`/`substring`
 *   count Unicode scalar values, whereas the VM counts UTF-16 code units;
 *   identical for the BMP, different only for astral characters. Case
 *   mapping uses Rust's Unicode tables instead of the JVM's.
 * - **Closures**: lifted to top-level `fn` items taking
 *   `&[Cell]` captures plus `&[Value]` arguments; every Rotlang function
 *   uses that same signature, so direct calls, closure calls and builtin
 *   callbacks share one calling convention. Brace-lambda arity leniency
 *   of the VM (missing argument = Unit, extra arguments dropped) is kept.
 * - **Exceptions**: `Result<Value, Thrown>` everywhere, `?` propagation,
 *   `try`/`catch` compiles to a `match` on the result. No panics cross
 *   generated code paths for script errors; runtime errors are thrown as
 *   the same `{message, kind, line, column}` map the VM produces. Sandbox
 *   limits of the VM (instruction budget, call depth) do not exist in AOT:
 *   deep recursion uses the native stack, as in any AOT export.
 * - **Interop**: a small C ABI (`ma3d_rot_init`, `ma3d_rot_call_main`,
 *   `ma3d_rot_last_error`, `ma3d_rot_abi_version`,
 *   `ma3d_rot_register_host`) plus a generated C header and a raw-JNI
 *   shim; Kotlin loads the library with [AotNativeLibrary] (desktop)
 *   or the Android twin in platform-android. Host functions declared
 *   in [AotOptions.hostFunctions] compile to `rot_host_call(id, args)`
 *   and reach the real Kotlin registry through the registered
 *   callback with typed tagged-JSON marshaling; see [AotHostBridge].
 *   Results of `main()` still cross as rendered text.
 * - **Determinism**: generation is a pure function of the parsed program:
 *   declaration order is preserved, lambda numbering follows traversal
 *   order, no timestamps, no hash-map iteration. Same source in, byte-
 *   identical Rust out (tested).
 * - **Typing**: generated code is dynamically typed like the VM (one
 *   `Value` enum), so AOT wins on dispatch/interpretation overhead, not
 *   yet on unboxing. A typed lowering driven by the checker is the next
 *   stage; the subset above is what makes that possible later.
 */
public enum class AotEntry {
    /** Run only the top-level initializer (VM `load` parity). */
    INITIALIZER_ONLY,

    /** Run the initializer, then call `main()` if present and print a non-Unit result. */
    INITIALIZER_AND_MAIN,

    /** No `main`: emit a library with the C ABI entry points only. */
    LIBRARY,
}

/** Knobs for [RotlangAot.generate]. */
public data class AotOptions(
    public val entry: AotEntry = AotEntry.INITIALIZER_AND_MAIN,
    /** Cargo package/lib name; must be a valid Rust crate name. */
    public val crateName: String = "ma3d_rot_aot",
    public val emitCargoToml: Boolean = true,
    public val emitCHeader: Boolean = true,
    /**
     * Host functions the program may call (normally every signature in
     * the engine registry: input/ECS/audio/net/UI/...). Sorted by name
     * and assigned stable ids at codegen; calls compile to the host
     * bridge callback registered at load time. See [AotHostBridge].
     */
    public val hostFunctions: List<HostSignature> = emptyList(),
    /**
     * Run the full VM pipeline (lexer/parser/checker/optimizer) first so
     * invalid programs are rejected with checker diagnostics. Declared
     * [hostFunctions] are registered as stubs for that check, so host
     * calls validate against their real signatures.
     */
    public val validateWithVmCompiler: Boolean = true,
) {
    init {
        require(crateName.matches(Regex("[A-Za-z][A-Za-z0-9_]*"))) {
            "crateName must be a valid Rust crate name, got '$crateName'"
        }
    }
}

/** One AOT diagnostic: a checker error or an unsupported-subset report. */
public data class AotDiagnostic(
    public val message: String,
    public val span: SourceSpan?,
) {
    override fun toString(): String = if (span != null) "AOT error at $span: $message" else "AOT error: $message"
}

/** Generated artifacts of one AOT compilation. */
public data class AotOutput(
    /** Complete single-file Rust source (runtime + program). */
    public val rustSource: String,
    /** `Cargo.toml` for building a cdylib/staticlib/rlib, when requested. */
    public val cargoToml: String?,
    /** C header for the FFI shim, when requested. */
    public val cHeader: String?,
    /** Rotlang function names that were generated, in declaration order. */
    public val functions: List<String>,
    /** Top-level global names, in declaration order. */
    public val globals: List<String>,
    /** Host table baked into the generated Rust, sorted by name; index = host id. */
    public val hostFunctions: List<HostSignature> = emptyList(),
    /** Non-fatal notes (partial paths, semantic divergences to be aware of). */
    public val warnings: List<String>,
    /** Modules merged by [RotlangAot.generateLinked], dependency order. */
    public val linkedModules: List<LinkedModuleInfo> = emptyList(),
    /** True when the program uses suspend/coroutines (scheduler emitted). */
    public val usesCoroutines: Boolean = false,
)

/** AOT generation outcome: artifacts or every diagnostic found. */
public sealed interface AotResult {
    public data class Ok(
        public val output: AotOutput,
    ) : AotResult

    public data class Failed(
        public val diagnostics: List<AotDiagnostic>,
    ) : AotResult
}

/** Entry point of the Rotlang -> Rust AOT backend. */
public object RotlangAot {
    /**
     * Builtins implemented by the embedded Rust runtime, including the
     * JSON and regex builtins. Any builtin outside this set is reported
     * as an unsupported diagnostic.
     */
    public val supportedBuiltins: Set<String> = AotRuntime.supportedBuiltins

    /** One-paragraph subset summary for tooling/CLI display. */
    public val subsetSummary: String =
        "Functions, val/var, control flow, strings, lists/maps, closures, match, " +
            "try/catch/throw, generators, suspend/coroutines on the deterministic " +
            "tick scheduler, named arguments on every call kind, linked imports, " +
            "function handles through the host bridge, json/regex and " +
            "${supportedBuiltins.size} builtins and declared host functions via " +
            "the registered callback."

    /** Generates Rust for Rotlang [source]; see the package docs for the subset. */
    public fun generate(
        source: String,
        options: AotOptions = AotOptions(),
    ): AotResult {
        if (options.validateWithVmCompiler) {
            val failure = validate(source, options, moduleSource = null)
            if (failure != null) return failure
        }
        val program =
            when (val parsed = Rotlang.parse(source)) {
                is ParseResult.Ok -> parsed.program
                is ParseResult.Failed ->
                    return AotResult.Failed(listOf(AotDiagnostic(parsed.error.message, parsed.error.span)))
            }
        return generateProgram(program, options)
    }

    /**
     * Generates Rust for [source] with its `import` graph resolved
     * through [moduleSource] (in-memory, file-backed, or the stdlib
     * source from rotlang-stdlib). The linker merges every module into
     * one program with mangled names and dependency-ordered
     * initializers, the checker validates the linked program, and
     * codegen emits a single self-contained Rust file; the merged
     * modules are reported in [AotOutput.linkedModules]. Link errors
     * (unknown module, cycle, missing export) are diagnostics, never
     * a partial export.
     */
    public fun generateLinked(
        source: String,
        moduleSource: ModuleSource,
        options: AotOptions = AotOptions(),
    ): AotResult {
        if (options.validateWithVmCompiler) {
            val failure = validate(source, options, moduleSource)
            if (failure != null) return failure
        }
        return when (val linked = ModuleLinker.linkSource(source, moduleSource)) {
            is LinkResult.Ok ->
                when (val generated = generateProgram(linked.program, options)) {
                    is AotResult.Ok ->
                        AotResult.Ok(generated.output.copy(linkedModules = linked.modules))
                    is AotResult.Failed -> generated
                }
            is LinkResult.Failed ->
                AotResult.Failed(
                    linked.errors.map { error -> AotDiagnostic(error.message, error.span) },
                )
        }
    }

    private fun validate(
        source: String,
        options: AotOptions,
        moduleSource: ModuleSource?,
    ): AotResult.Failed? {
        val validationRegistry = HostRegistry()
        for (signature in options.hostFunctions) {
            if (!validationRegistry.isRegistered(signature.name)) {
                validationRegistry.register(signature) { defaultHostValue(signature.returnTypeName) }
            }
        }
        val compileOptions =
            if (moduleSource != null) {
                CompileOptions(moduleSource = moduleSource)
            } else {
                CompileOptions()
            }
        return when (val compiled = Rotlang.compile(source, validationRegistry, compileOptions)) {
            is CompileResult.Ok -> null
            is CompileResult.Failed ->
                AotResult.Failed(
                    compiled.errors.map { error ->
                        AotDiagnostic(
                            error.message +
                                if (error.message.contains("needs a module source")) {
                                    "; use RotlangAot.generateLinked(source, moduleSource, options) " +
                                        "so imports are linked before AOT codegen"
                                } else {
                                    " (AOT validation runs the VM checker with the declared host functions)"
                                },
                            error.span,
                        )
                    },
                )
        }
    }

    /**
     * Generates Rust for an already-parsed [program]. No checker validation
     * runs here; callers that bypass [generate] own that responsibility.
     * Unsupported constructs are still reported as diagnostics.
     */
    public fun generateProgram(
        program: Program,
        options: AotOptions = AotOptions(),
    ): AotResult = AotCodegen(program, options).generate()

    private fun defaultHostValue(typeName: String): RotValue =
        when (typeName) {
            "Int" -> RotValue.IntValue(0)
            "Float" -> RotValue.FloatValue(0.0)
            "Bool" -> RotValue.BoolValue(false)
            "String" -> RotValue.StringValue("")
            "List" -> RotValue.ListValue(emptyList())
            "Map" -> RotValue.MapValue(emptyMap())
            "Null" -> RotValue.NullValue
            else -> RotValue.UnitValue
        }
}
