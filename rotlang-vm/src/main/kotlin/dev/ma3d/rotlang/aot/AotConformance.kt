package dev.ma3d.rotlang.aot

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.vm.AstWalk
import dev.ma3d.rotlang.vm.Builtins
import dev.ma3d.rotlang.vm.CompileOptions
import dev.ma3d.rotlang.vm.Expr
import dev.ma3d.rotlang.vm.LoadResult
import dev.ma3d.rotlang.vm.ModuleSource
import dev.ma3d.rotlang.vm.ParseResult
import dev.ma3d.rotlang.vm.Program
import dev.ma3d.rotlang.vm.Rotlang
import dev.ma3d.rotlang.vm.ScriptModule
import dev.ma3d.rotlang.vm.Stmt
import dev.ma3d.rotlang.vm.VmResult

/**
 * AOT conformance tooling: what a program uses, whether the AOT subset
 * covers it, and whether the VM and the AOT backend agree on a corpus.
 *
 * The AOT contract is "supported subset, or a diagnostic — never a silent
 * miscompile". Keeping that contract honest needs measurement, not hope:
 *
 * - [census] counts every construct a program uses (expressions,
 *   statements, declarations, builtins, host calls), so an export report
 *   can say exactly which language surface a game depends on.
 * - [coverage] cross-checks the census against
 *   [RotlangAot.supportedBuiltins] and the declared host table, naming the
 *   gaps before codegen runs.
 * - [runCorpus] is the differential harness: each case runs on the VM and
 *   generates through AOT twice. VM-ok/AOT-failed is a coverage gap,
 *   VM-failed/AOT-ok is a checker disagreement, and non-identical Rust
 *   from identical source breaks the determinism guarantee. All three are
 *   reported per case instead of failing on the first one, so a wave can
 *   see the whole gap list at once.
 */
public object AotConformance {
    /** Construct census of one program. */
    public data class Census(
        /** Expression node kind -> count (e.g. "Binary", "Lambda"). */
        public val expressions: Map<String, Int>,
        /** Statement node kind -> count (e.g. "While", "Return"). */
        public val statements: Map<String, Int>,
        public val functionCount: Int,
        public val suspendFunctionCount: Int,
        public val genericFunctionCount: Int,
        public val typeDeclarationCount: Int,
        public val importCount: Int,
        /** Builtin names called, sorted. */
        public val builtinsUsed: List<String>,
        /** Called names that are neither declared, builtin nor suspend intrinsic. */
        public val externalCalls: List<String>,
        public val usesCoroutines: Boolean,
        public val usesGenerators: Boolean,
        public val usesClosures: Boolean,
    ) {
        public val totalNodes: Int
            get() = expressions.values.sum() + statements.values.sum()

        public fun render(): String {
            val out = StringBuilder()
            out.append(
                "$totalNodes node(s), $functionCount function(s) " +
                    "($suspendFunctionCount suspend, $genericFunctionCount generic), " +
                    "$typeDeclarationCount type(s), $importCount import(s)\n",
            )
            out.append("  expressions: ${expressions.entries.joinToString(", ") { "${it.key}=${it.value}" }}\n")
            out.append("  statements: ${statements.entries.joinToString(", ") { "${it.key}=${it.value}" }}\n")
            out.append("  builtins: ${builtinsUsed.joinToString(", ").ifEmpty { "(none)" }}\n")
            out.append("  external calls: ${externalCalls.joinToString(", ").ifEmpty { "(none)" }}")
            return out.toString()
        }
    }

    private val SUSPEND_INTRINSICS =
        setOf(
            "delayTicks",
            "await",
            "awaitResult",
            "yieldNow",
            "launch",
            "async",
            "withTimeout",
            "coroutineScope",
            "channelSend",
            "channelReceive",
            "taskState",
            "cancelTask",
        )

    /** Counts every construct [program] uses. */
    public fun census(program: Program): Census {
        val expressions = sortedMapOf<String, Int>()
        val statements = sortedMapOf<String, Int>()
        val builtins = sortedSetOf<String>()
        val external = sortedSetOf<String>()
        val declared =
            program.functions.map { it.name }.toSet() +
                program.types.flatMap { type -> (type.methods + type.companionMethods).map { it.name } }
        var closures = false
        var generators = false
        AstWalk.forEachExpr(program) { expr ->
            val kind = expr::class.simpleName ?: "Expr"
            expressions[kind] = (expressions[kind] ?: 0) + 1
            when (expr) {
                is Expr.Lambda -> closures = true
                is Expr.Call ->
                    when {
                        expr.name in declared -> Unit
                        Builtins.signature(expr.name) != null -> builtins += expr.name
                        expr.name in SUSPEND_INTRINSICS -> Unit
                        expr.name.startsWith("__rot_") -> Unit
                        else -> external += expr.name
                    }
                else -> Unit
            }
        }
        AstWalk.forEachStmt(program) { statement ->
            val kind = statement::class.simpleName ?: "Stmt"
            statements[kind] = (statements[kind] ?: 0) + 1
            if (statement is Stmt.Yield) generators = true
        }
        return Census(
            expressions = expressions,
            statements = statements,
            functionCount = program.functions.size,
            suspendFunctionCount = program.functions.count { it.suspend },
            genericFunctionCount = program.functions.count { it.typeParameters.isNotEmpty() },
            typeDeclarationCount = program.types.size,
            importCount = program.imports.size,
            builtinsUsed = builtins.toList(),
            externalCalls = external.toList(),
            usesCoroutines =
                program.functions.any { it.suspend } ||
                    expressions.keys.any { it == "Lambda" } &&
                    hasSuspendCall(program),
            usesGenerators = generators,
            usesClosures = closures,
        )
    }

    private fun hasSuspendCall(program: Program): Boolean {
        var found = false
        AstWalk.forEachExpr(program) { expr ->
            if (expr is Expr.Call && expr.name in SUSPEND_INTRINSICS) found = true
        }
        return found
    }

    /** Parses and censuses [source]; null when it does not parse. */
    public fun censusSource(source: String): Census? =
        when (val parsed = Rotlang.parse(source)) {
            is ParseResult.Ok -> census(parsed.program)
            is ParseResult.Failed -> null
        }

    /** AOT coverage of one program against the supported subset. */
    public data class Coverage(
        public val census: Census,
        /** Builtins the program calls that the Rust runtime does not implement. */
        public val unsupportedBuiltins: List<String>,
        /** External calls missing from the declared host table. */
        public val undeclaredHostCalls: List<String>,
    ) {
        public val isCovered: Boolean
            get() = unsupportedBuiltins.isEmpty() && undeclaredHostCalls.isEmpty()

        public fun render(): String =
            when {
                isCovered ->
                    "AOT coverage: full (${census.builtinsUsed.size} builtin(s), " +
                        "${census.externalCalls.size} host call(s) declared)"
                else ->
                    buildString {
                        append("AOT coverage gaps:")
                        if (unsupportedBuiltins.isNotEmpty()) {
                            append("\n  unsupported builtins: ${unsupportedBuiltins.joinToString(", ")}")
                        }
                        if (undeclaredHostCalls.isNotEmpty()) {
                            append("\n  undeclared host calls: ${undeclaredHostCalls.joinToString(", ")}")
                        }
                    }
            }
    }

    /** Cross-checks [program] against the AOT subset and [hostFunctionNames]. */
    public fun coverage(
        program: Program,
        hostFunctionNames: Set<String> = emptySet(),
    ): Coverage {
        val census = census(program)
        return Coverage(
            census = census,
            unsupportedBuiltins = census.builtinsUsed.filter { it !in RotlangAot.supportedBuiltins },
            undeclaredHostCalls = census.externalCalls.filter { it !in hostFunctionNames },
        )
    }

    /** One differential corpus case. */
    public data class CorpusCase(
        public val name: String,
        public val source: String,
        /** Function to call on the VM after loading; null runs only the initializer. */
        public val call: String? = null,
        public val arguments: List<RotValue> = emptyList(),
    )

    /** How the VM and AOT agreed on one corpus case. */
    public enum class Agreement {
        /** Both accept; generated Rust is deterministic. */
        BOTH_OK,

        /** VM accepts, AOT reports diagnostics: a subset coverage gap. */
        VM_ONLY,

        /** AOT accepts what the VM checker rejects: a validation disagreement. */
        AOT_ONLY,

        /** Both reject (invalid program, correctly refused twice). */
        BOTH_FAILED,

        /** Same source generated different Rust: determinism is broken. */
        NONDETERMINISTIC,
    }

    /** Outcome of one corpus case. */
    public data class CaseResult(
        public val name: String,
        public val agreement: Agreement,
        public val vmOutput: List<String>,
        public val vmError: String?,
        public val aotDiagnostics: List<String>,
        public val rustLines: Int,
        public val census: Census?,
    )

    /** Aggregate outcome of a corpus run. */
    public data class CorpusReport(
        public val cases: List<CaseResult>,
        /** Supported builtins no case exercised, sorted. */
        public val unexercisedBuiltins: List<String>,
    ) {
        public fun byAgreement(agreement: Agreement): List<CaseResult> = cases.filter { it.agreement == agreement }

        /** True when every case agrees and generation is deterministic. */
        public val isConformant: Boolean
            get() =
                cases.all {
                    it.agreement == Agreement.BOTH_OK || it.agreement == Agreement.BOTH_FAILED
                }

        public fun render(): String {
            val out = StringBuilder()
            out.append(
                "AOT conformance: ${cases.size} case(s), " +
                    "${byAgreement(Agreement.BOTH_OK).size} both-ok, " +
                    "${byAgreement(Agreement.VM_ONLY).size} vm-only, " +
                    "${byAgreement(Agreement.AOT_ONLY).size} aot-only, " +
                    "${byAgreement(Agreement.BOTH_FAILED).size} both-failed, " +
                    "${byAgreement(Agreement.NONDETERMINISTIC).size} nondeterministic\n",
            )
            for (case in cases) {
                out.append("  [${case.agreement}] ${case.name}")
                if (case.aotDiagnostics.isNotEmpty()) {
                    out.append(": ${case.aotDiagnostics.first()}")
                }
                out.append('\n')
            }
            out.append("  unexercised supported builtins: ${unexercisedBuiltins.size}")
            return out.toString()
        }
    }

    /**
     * Runs [cases] differentially. [host] supplies the VM registry (its
     * signatures become the AOT host table); [moduleSource] enables
     * imports on both sides. The registry is only read.
     */
    public fun runCorpus(
        cases: List<CorpusCase>,
        host: HostRegistry = HostRegistry(),
        moduleSource: ModuleSource? = null,
    ): CorpusReport {
        val options =
            AotOptions(hostFunctions = host.signatures())
        val results = cases.map { case -> runCase(case, host, moduleSource, options) }
        val exercised =
            results.flatMap { it.census?.builtinsUsed ?: emptyList() }.toSet()
        return CorpusReport(
            cases = results,
            unexercisedBuiltins = (RotlangAot.supportedBuiltins - exercised).sorted(),
        )
    }

    private fun runCase(
        case: CorpusCase,
        host: HostRegistry,
        moduleSource: ModuleSource?,
        options: AotOptions,
    ): CaseResult {
        val module =
            ScriptModule(
                host.snapshot(),
                compileOptions = CompileOptions(moduleSource = moduleSource),
            )
        var vmError: String? = null
        when (val loaded = module.load(case.source)) {
            is LoadResult.Ok -> {
                module.coroutines?.runUntilIdle()
                if (case.call != null) {
                    when (val called = module.call(case.call, case.arguments)) {
                        is VmResult.Ok -> Unit
                        is VmResult.Err -> vmError = called.error.toString()
                    }
                }
            }
            is LoadResult.CompileFailed -> vmError = loaded.errors.joinToString("; ") { it.message }
            is LoadResult.RuntimeFailed -> vmError = loaded.error.toString()
        }
        val vmOk = vmError == null

        val first =
            if (moduleSource != null) {
                RotlangAot.generateLinked(case.source, moduleSource, options)
            } else {
                RotlangAot.generate(case.source, options)
            }
        var rustLines = 0
        var diagnostics = emptyList<String>()
        var deterministic = true
        val aotOk =
            when (first) {
                is AotResult.Ok -> {
                    rustLines = first.output.rustSource.count { it == '\n' } + 1
                    val second =
                        if (moduleSource != null) {
                            RotlangAot.generateLinked(case.source, moduleSource, options)
                        } else {
                            RotlangAot.generate(case.source, options)
                        }
                    deterministic =
                        second is AotResult.Ok &&
                        second.output.rustSource == first.output.rustSource
                    true
                }
                is AotResult.Failed -> {
                    diagnostics = first.diagnostics.map { it.toString() }
                    false
                }
            }
        val agreement =
            when {
                vmOk && aotOk && !deterministic -> Agreement.NONDETERMINISTIC
                vmOk && aotOk -> Agreement.BOTH_OK
                vmOk && !aotOk -> Agreement.VM_ONLY
                !vmOk && aotOk -> Agreement.AOT_ONLY
                else -> Agreement.BOTH_FAILED
            }
        return CaseResult(
            name = case.name,
            agreement = agreement,
            vmOutput = module.output,
            vmError = vmError,
            aotDiagnostics = diagnostics,
            rustLines = rustLines,
            census = censusSource(case.source),
        )
    }
}
