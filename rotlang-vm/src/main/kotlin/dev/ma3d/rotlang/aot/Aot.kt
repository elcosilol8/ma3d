package dev.ma3d.rotlang.aot

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.vm.CompileResult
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
 * - The `jsonParse`/`jsonStringify` and `regexMatch`/`regexFind`/
 *   `regexReplace` builtins, via a JSON reader/writer and a Thompson-NFA
 *   regex engine embedded in the Rust runtime mirroring `RotJson` /
 *   `RotRegex` semantics (step budget included).
 *
 * ## Not supported yet (reported as diagnostics, never silently miscompiled)
 * - `import` (needs the module linker to run before AOT), host functions
 *   (the Kotlin host registry has no Rust counterpart yet; see FFI notes),
 *   named arguments on closure calls, and suspend functions/lambdas plus
 *   the coroutine intrinsics (the deterministic scheduler has no Rust
 *   counterpart yet; coroutine code uses the bytecode export).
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
 *   `ma3d_rot_last_error`, `ma3d_rot_abi_version`) plus a generated C
 *   header. Kotlin reaches it via JNI (hand-written shim or the `jni`
 *   crate), JNA, or Panama FFM; see [AotFfi] for the evaluated options.
 *   Rich value marshaling (lists/maps/closures across the boundary) is
 *   deliberately not in the prototype ABI: results cross as rendered text.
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
     * Run the full VM pipeline (lexer/parser/checker/optimizer) first so
     * invalid programs are rejected with checker diagnostics. Host
     * functions are unknown to that check and therefore rejected: the AOT
     * prototype has no host bridge yet.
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
    /** Non-fatal notes (partial paths, semantic divergences to be aware of). */
    public val warnings: List<String>,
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
            "try/catch/throw, generators, json/regex and ${supportedBuiltins.size} " +
            "builtins; no imports, host functions, or suspend/coroutines yet."

    /** Generates Rust for Rotlang [source]; see the package docs for the subset. */
    public fun generate(
        source: String,
        options: AotOptions = AotOptions(),
    ): AotResult {
        if (options.validateWithVmCompiler) {
            when (val compiled = Rotlang.compile(source, HostRegistry())) {
                is CompileResult.Ok -> Unit
                is CompileResult.Failed ->
                    return AotResult.Failed(
                        compiled.errors.map { error ->
                            AotDiagnostic(
                                error.message +
                                    " (AOT validation runs the VM checker with no host functions registered)",
                                error.span,
                            )
                        },
                    )
            }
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
     * Generates Rust for an already-parsed [program]. No checker validation
     * runs here; callers that bypass [generate] own that responsibility.
     * Unsupported constructs are still reported as diagnostics.
     */
    public fun generateProgram(
        program: Program,
        options: AotOptions = AotOptions(),
    ): AotResult = AotCodegen(program, options).generate()
}
