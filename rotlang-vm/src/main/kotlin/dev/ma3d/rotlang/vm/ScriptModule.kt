package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.RotValue
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/** Outcome of compiling Rotlang source through lexer, parser, checker and bytecode compiler. */
public sealed interface CompileResult {
    public data class Ok(
        public val module: CompiledModule,
        public val warnings: List<ScriptError> = emptyList(),
        public val optimizerStats: OptimizerStats = OptimizerStats(),
        public val linkedModules: List<LinkedModuleInfo> = emptyList(),
    ) : CompileResult

    public data class Failed(
        public val errors: List<ScriptError>,
    ) : CompileResult
}

/**
 * Compilation knobs. [optimizeLevel]: 0 = none, 1 = AST optimizer,
 * 2 = AST optimizer + bytecode peephole. [moduleSource] resolves `import`
 * declarations; without it, imports are a compile error.
 */
public data class CompileOptions(
    public val optimizeLevel: Int = 1,
    public val moduleSource: ModuleSource? = null,
) {
    init {
        require(optimizeLevel in 0..2) { "optimizeLevel must be 0, 1 or 2" }
    }
}

/** Entry point of the Rotlang pipeline: source text in, bytecode module or diagnostics out. */
public object Rotlang {
    /**
     * Compiles [source] against the host functions currently registered in
     * [host]. The registry is only read (signatures), never mutated; host
     * functions registered after compilation are not visible to the script.
     */
    public fun compile(
        source: String,
        host: HostRegistry,
    ): CompileResult = compile(source, host, CompileOptions())

    public fun compile(
        source: String,
        host: HostRegistry,
        options: CompileOptions,
    ): CompileResult {
        val lexed = Lexer(source).tokenize()
        if (lexed.errors.isNotEmpty()) return CompileResult.Failed(lexed.errors)
        var program =
            when (val parsed = Parser(lexed.tokens).parseProgram()) {
                is ParseResult.Ok -> parsed.program
                is ParseResult.Failed -> return CompileResult.Failed(listOf(parsed.error))
            }
        var linkedModules: List<LinkedModuleInfo> = emptyList()
        if (program.imports.isNotEmpty()) {
            val moduleSource =
                options.moduleSource
                    ?: return CompileResult.Failed(
                        program.imports.map { import ->
                            ScriptError(
                                ErrorKind.CHECK,
                                "Import of '${import.module}' needs a module source " +
                                    "(CompileOptions.moduleSource)",
                                import.span,
                            )
                        },
                    )
            when (val linked = ModuleLinker.link(program, moduleSource)) {
                is LinkResult.Ok -> {
                    program = linked.program
                    linkedModules = linked.modules
                }
                is LinkResult.Failed -> return CompileResult.Failed(linked.errors)
            }
        }
        // Check first so the optimizer can never delete a type error or a
        // warning along with dead code; then optimize and check again for
        // the program that actually gets compiled.
        val firstCheck =
            when (val result = Checker(program, host).check()) {
                is CheckResult.Ok -> result.checked
                is CheckResult.Failed -> return CompileResult.Failed(result.errors)
            }
        var stats = OptimizerStats()
        if (options.optimizeLevel >= 1) {
            val (optimized, astStats) = RotlangOptimizer.optimizeProgram(program)
            program = optimized
            stats += astStats
        }
        val checked =
            if (options.optimizeLevel >= 1) {
                when (val result = Checker(program, host).check()) {
                    is CheckResult.Ok -> result.checked.also { it.warnings = firstCheck.warnings }
                    is CheckResult.Failed -> return CompileResult.Failed(result.errors)
                }
            } else {
                firstCheck
            }
        var module = Compiler(checked, host).compile()
        if (options.optimizeLevel >= 2) {
            val (optimized, bytecodeStats) = RotlangOptimizer.optimizeModule(module)
            module = optimized
            stats += bytecodeStats
        }
        return CompileResult.Ok(module, checked.warnings, stats, linkedModules)
    }

    /** Parses [source] to a [Program] without checking; for tooling. */
    public fun parse(source: String): ParseResult {
        val lexed = Lexer(source).tokenize()
        if (lexed.errors.isNotEmpty()) {
            return ParseResult.Failed(lexed.errors.first())
        }
        return Parser(lexed.tokens).parseProgram()
    }

    /** SHA-256 hex digest of [source], used for hot-reload change detection. */
    public fun sourceHash(source: String): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(source.toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte) }
}

/** Outcome of loading (or reloading) a [ScriptModule]. */
public sealed interface LoadResult {
    public data class Ok(
        public val preservedGlobals: List<String>,
    ) : LoadResult

    public data class CompileFailed(
        public val errors: List<ScriptError>,
    ) : LoadResult

    public data class RuntimeFailed(
        public val error: VmError,
        public val span: SourceSpan?,
    ) : LoadResult
}

/** Outcome of a hot-reload check. */
public sealed interface ReloadResult {
    /** Source unchanged (same hash, or same file stamp); nothing recompiled. */
    public data object Unchanged : ReloadResult

    /** New source compiled and swapped in; [preservedGlobals] kept their values. */
    public data class Reloaded(
        public val preservedGlobals: List<String>,
    ) : ReloadResult

    /** New source did not compile; the previous module keeps running untouched. */
    public data class CompileFailed(
        public val errors: List<ScriptError>,
    ) : ReloadResult

    /** New initializer failed at runtime; the previous module and state were restored. */
    public data class RuntimeFailed(
        public val error: VmError,
        public val span: SourceSpan?,
    ) : ReloadResult
}

/**
 * A loaded Rotlang script instance bound to one [HostRegistry], with
 * hot reload.
 *
 * State semantics on reload: top-level `var` globals that exist (as `var`,
 * with a compatible type) in both the old and the new source keep their
 * current values; their initializer expressions still evaluate but the
 * assignment is skipped. Top-level `let` globals are tuning constants and
 * always take the new source's value. New globals initialize normally,
 * removed globals disappear. A reload that fails to compile or whose
 * initializer fails leaves the previous module and state fully intact.
 * The host registry is never recreated or mutated by reloads.
 *
 * [stampProvider] decides whether a file changed for the no-argument
 * [reloadIfChanged]; injectable for tests. The default is `mtime:size`.
 * Content is additionally hash-checked, so touching a file without changing
 * it reports [ReloadResult.Unchanged].
 */
public class ScriptModule(
    private val host: HostRegistry,
    limits: VmLimits = VmLimits(),
    private val compileOptions: CompileOptions = CompileOptions(),
    private val stampProvider: (Path) -> String = { path ->
        "${Files.getLastModifiedTime(path).toMillis()}:${Files.size(path)}"
    },
) {
    private val vm: RotVm = RotVm(host, limits)
    private var module: CompiledModule? = null
    private var globals: ScriptGlobals? = null
    private var scheduler: CoroutineScheduler? = null
    private var hash: String? = null
    private var file: Path? = null
    private var fileStamp: String? = null
    private val outputLines: MutableList<String> = mutableListOf()

    public val isLoaded: Boolean
        get() = module != null

    /** Lines emitted by `print`/`log` since load or the last [clearOutput]. */
    public val output: List<String>
        get() = outputLines.toList()

    public fun clearOutput() {
        outputLines.clear()
    }

    /** The currently running compiled module, for tooling/disassembly. */
    public fun compiledModule(): CompiledModule? = module

    /**
     * The deterministic coroutine scheduler bound to the loaded module, or
     * null before load. The host advances it once per tick:
     * `module.coroutines?.advance()` after calling the script tick function.
     * Hot reload cancels every task and binds a fresh scheduler, so
     * coroutines never observe a half-swapped module.
     */
    public val coroutines: CoroutineScheduler?
        get() = scheduler

    /** Advances coroutine time by [ticks] ticks; no-op report before load. */
    public fun advanceCoroutines(ticks: Long = 1): SchedulerReport =
        scheduler?.advance(ticks)
            ?: SchedulerReport(0, 0, 0, 0, 0, 0, budgetExceeded = false)

    public fun functionNames(): List<String> = module?.functions?.map { it.name } ?: emptyList()

    /** Current value of a global, or null if unknown/uninitialized/not loaded. */
    public fun global(name: String): RotValue? {
        val current = module ?: return null
        val store = globals ?: return null
        val index = current.globals.indexOfFirst { it.name == name }
        return if (index < 0) null else store.values[index]
    }

    /** Snapshot of all initialized globals by name. */
    public fun globals(): Map<String, RotValue> {
        val current = module ?: return emptyMap()
        val store = globals ?: return emptyMap()
        val result = LinkedHashMap<String, RotValue>()
        current.globals.forEachIndexed { index, info ->
            store.values[index]?.let { result[info.name] = it }
        }
        return result
    }

    /**
     * Writes a mutable global, e.g. restoring tuning state from a save game.
     * Returns false when not loaded, the global is unknown, or it is not
     * declared mutable. The value kind must match the current value kind.
     */
    public fun setGlobal(
        name: String,
        value: RotValue,
    ): Boolean {
        val current = module ?: return false
        val store = globals ?: return false
        val index = current.globals.indexOfFirst { it.name == name }
        if (index < 0 || !current.globals[index].mutable) return false
        val existing = store.values[index]
        if (existing != null && existing::class != value::class) return false
        store.values[index] = value
        return true
    }

    /** Compiles and loads [source], replacing any previous module and state. */
    public fun load(source: String): LoadResult {
        file = null
        fileStamp = null
        return install(source, preserveState = false)
    }

    /** Loads a script file and remembers it for the no-argument [reloadIfChanged]. */
    public fun loadFile(path: Path): LoadResult {
        val source = Files.readString(path)
        val result = install(source, preserveState = false)
        if (result is LoadResult.Ok) {
            file = path
            fileStamp = stampProvider(path)
        }
        return result
    }

    /**
     * Hot-reloads from [source] if its hash differs from the running source.
     * On a module that was never loaded this behaves like [load] but reports
     * [ReloadResult.Reloaded].
     */
    public fun reloadIfChanged(source: String): ReloadResult {
        if (module != null && Rotlang.sourceHash(source) == hash) return ReloadResult.Unchanged
        return when (val result = install(source, preserveState = true)) {
            is LoadResult.Ok -> ReloadResult.Reloaded(result.preservedGlobals)
            is LoadResult.CompileFailed -> ReloadResult.CompileFailed(result.errors)
            is LoadResult.RuntimeFailed -> ReloadResult.RuntimeFailed(result.error, result.span)
        }
    }

    /** Hot-reloads from the file given to [loadFile] if its stamp changed. */
    public fun reloadIfChanged(): ReloadResult {
        val path =
            file ?: return ReloadResult.CompileFailed(
                listOf(ScriptError(ErrorKind.RUNTIME, "No script file is loaded; use loadFile first", null)),
            )
        val stamp = stampProvider(path)
        if (stamp == fileStamp) return ReloadResult.Unchanged
        val source = Files.readString(path)
        val result = reloadIfChanged(source)
        if (result !is ReloadResult.CompileFailed && result !is ReloadResult.RuntimeFailed) {
            fileStamp = stamp
        }
        return result
    }

    /** Calls a script function. The host registry instance is the one given at construction. */
    public fun call(
        name: String,
        arguments: List<RotValue> = emptyList(),
    ): VmResult {
        val current =
            module
                ?: return VmResult.Err(VmError.NotLoaded("No script is loaded"), null, 0)
        val store = globals ?: return VmResult.Err(VmError.NotLoaded("No script is loaded"), null, 0)
        return vm.call(current, name, arguments, store, outputLines, scheduler)
    }

    private fun install(
        source: String,
        preserveState: Boolean,
    ): LoadResult {
        val compiled =
            when (val result = Rotlang.compile(source, host, compileOptions)) {
                is CompileResult.Ok -> result.module
                is CompileResult.Failed -> return LoadResult.CompileFailed(result.errors)
            }
        val oldModule = module
        val oldGlobals = globals
        val newGlobals = ScriptGlobals(compiled.globals.size)
        val preservedIndices = mutableSetOf<Int>()
        val preservedNames = mutableListOf<String>()
        if (preserveState && oldModule != null && oldGlobals != null) {
            compiled.globals.forEachIndexed { newIndex, info ->
                if (!info.mutable) return@forEachIndexed
                val oldIndex = oldModule.globals.indexOfFirst { it.name == info.name && it.mutable }
                if (oldIndex < 0) return@forEachIndexed
                val value = oldGlobals.values[oldIndex] ?: return@forEachIndexed
                val rich = info.richType
                val compatible =
                    when {
                        rich == null || rich == TypeExpr.ANY -> value
                        rich == TypeExpr.FLOAT && value is RotValue.IntValue ->
                            RotValue.FloatValue(value.value.toDouble())
                        value.typeName == rich.erased().displayName -> value
                        else -> null
                    }
                if (compatible != null) {
                    newGlobals.values[newIndex] = compatible
                    preservedIndices += newIndex
                    preservedNames += info.name
                }
            }
        }
        // The scheduler exists before the initializer runs so top-level
        // `launch { ... }` works; on failure it is discarded with the
        // half-initialized module and the previous scheduler keeps running.
        val newScheduler = CoroutineScheduler(vm, compiled, newGlobals, outputLines)
        val result =
            vm.runInitializer(compiled, newGlobals, outputLines, preservedIndices, newScheduler)
        return when (result) {
            is VmResult.Ok -> {
                // Cancel old tasks and deliver cancellation so their
                // cleanup runs before the swap; bounded rounds in case
                // cleanup launches new work on the old scheduler.
                scheduler?.let { old ->
                    repeat(10) {
                        if (old.activeCount() == 0) return@repeat
                        old.cancelAll("hot reload")
                        old.runReady()
                    }
                }
                module = compiled
                globals = newGlobals
                scheduler = newScheduler
                hash = Rotlang.sourceHash(source)
                LoadResult.Ok(preservedNames)
            }
            is VmResult.Err -> {
                // Roll back: previous module/globals/hash were never swapped.
                LoadResult.RuntimeFailed(result.error, result.span)
            }
        }
    }
}
