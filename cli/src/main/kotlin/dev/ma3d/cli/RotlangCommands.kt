package dev.ma3d.cli

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.RotValues
import dev.ma3d.rotlang.stdlib.RotTesting
import dev.ma3d.rotlang.stdlib.RotlangStdlib
import dev.ma3d.rotlang.vm.AstFormatter
import dev.ma3d.rotlang.vm.CompileOptions
import dev.ma3d.rotlang.vm.CompileResult
import dev.ma3d.rotlang.vm.FileModuleSource
import dev.ma3d.rotlang.vm.InMemoryPackageRegistry
import dev.ma3d.rotlang.vm.KotlinTranspiler
import dev.ma3d.rotlang.vm.LoadResult
import dev.ma3d.rotlang.vm.Lockfile
import dev.ma3d.rotlang.vm.PackageManifest
import dev.ma3d.rotlang.vm.PackageRelease
import dev.ma3d.rotlang.vm.PackageResolver
import dev.ma3d.rotlang.vm.ResolveResult
import dev.ma3d.rotlang.vm.RotExamples
import dev.ma3d.rotlang.vm.Rotlang
import dev.ma3d.rotlang.vm.RotlangRepl
import dev.ma3d.rotlang.vm.ScriptModule
import dev.ma3d.rotlang.vm.VmResult
import java.io.File

/**
 * Rotlang toolchain commands: `rot run|check|fmt|disasm|transpile|test|repl|
 * examples|docs|pkg`. Scripts run with the full standard library registered
 * and imports resolved relative to the script's directory.
 */
internal object RotlangCommands {
    fun usage(): List<String> =
        listOf(
            "usage: ma3d rot <command> [args]",
            "  run <file.rot> [function]   run a script (calls main when present)",
            "  check <file.rot>            type-check and report warnings",
            "  fmt <file.rot> [--write]    format (prints unless --write)",
            "  disasm <file.rot>           print bytecode disassembly",
            "  transpile <file.rot>        print generated Kotlin",
            "  test <file.rot>             run test* functions with assert* helpers",
            "  repl                        interactive model REPL (reads stdin lines)",
            "  examples [name]             list or run a bundled example",
            "  docs [query]                search the stdlib catalog",
            "  pkg check <rot.toml>        validate a package manifest",
            "  pkg resolve <rot.toml> <registry-dir>  resolve and print a lockfile",
            "  export <file.rot> [options]  AOT export to a native library (see ma3d help export)",
            "  lsp [--stdio]       Rotlang language server over stdio (see ma3d help lsp)",
        )

    private fun registry(): HostRegistry = HostRegistry().also { RotlangStdlib.registerAll(it) }

    private fun optionsFor(file: File): CompileOptions =
        CompileOptions(
            optimizeLevel = 1,
            moduleSource = FileModuleSource(file.absoluteFile.parentFile.toPath()),
        )

    private fun readScript(
        args: List<String>,
        workingDir: File,
    ): Pair<File, String>? {
        val path = args.firstOrNull() ?: return null
        val file = File(workingDir, path)
        if (!file.isFile) return null
        return file to file.readText()
    }

    fun run(
        args: List<String>,
        workingDir: File,
        stdin: List<String>,
    ): CliResult {
        if (args.isEmpty()) return CliResult(2, usage())
        return when (args[0]) {
            "run" -> runScript(args.drop(1), workingDir)
            "check" -> checkScript(args.drop(1), workingDir)
            "fmt" -> formatScript(args.drop(1), workingDir)
            "disasm" -> disassemble(args.drop(1), workingDir)
            "transpile" -> transpile(args.drop(1), workingDir)
            "test" -> testScript(args.drop(1), workingDir)
            "repl" -> repl(stdin)
            "examples" -> examples(args.drop(1))
            "docs" -> docs(args.drop(1))
            "pkg" -> pkg(args.drop(1), workingDir)
            "export" -> ExportCommand.export(args.drop(1), workingDir, json = false)
            "lsp" -> LspCommand.run(args.drop(1), workingDir, stdin)
            "help", "--help" -> CliResult(0, usage())
            else -> CliResult(2, listOf("unknown rot command: ${args[0]}") + usage())
        }
    }

    private fun runScript(
        args: List<String>,
        workingDir: File,
    ): CliResult {
        val (file, source) =
            readScript(args, workingDir)
                ?: return CliResult(2, listOf("run needs an existing .rot file"))
        val module = ScriptModule(registry(), compileOptions = optionsFor(file))
        when (val load = module.load(source)) {
            is LoadResult.CompileFailed ->
                return CliResult(1, load.errors.map { "error: $it" })
            is LoadResult.RuntimeFailed ->
                return CliResult(1, module.output + "error: ${load.error.message}")
            is LoadResult.Ok -> Unit
        }
        val function =
            args.getOrNull(1)
                ?: if ("main" in module.functionNames()) "main" else null
        if (function == null) return CliResult(0, module.output)
        return when (val result = module.call(function)) {
            is VmResult.Ok -> {
                val lines = module.output.toMutableList()
                if (result.value != RotValue.UnitValue) {
                    lines += "= ${RotValues.render(result.value)}"
                }
                CliResult(0, lines)
            }
            is VmResult.Err -> CliResult(1, module.output + "error: ${result.error.message}")
        }
    }

    private fun checkScript(
        args: List<String>,
        workingDir: File,
    ): CliResult {
        val (file, source) =
            readScript(args, workingDir)
                ?: return CliResult(2, listOf("check needs an existing .rot file"))
        return when (val result = Rotlang.compile(source, registry(), optionsFor(file))) {
            is CompileResult.Failed -> CliResult(1, result.errors.map { "error: $it" })
            is CompileResult.Ok -> {
                val lines =
                    result.warnings.map { "warning: $it" } +
                        "ok: ${file.name} (${result.module.instructionCount} instructions, " +
                        "${result.module.functions.size} functions)"
                CliResult(0, lines)
            }
        }
    }

    private fun formatScript(
        args: List<String>,
        workingDir: File,
    ): CliResult {
        val (file, source) =
            readScript(args, workingDir)
                ?: return CliResult(2, listOf("fmt needs an existing .rot file"))
        val formatted =
            AstFormatter.formatSource(source)
                ?: return CliResult(1, listOf("error: cannot parse ${file.name}"))
        return if ("--write" in args) {
            file.writeText(formatted)
            CliResult(0, listOf("formatted ${file.name}"))
        } else {
            CliResult(0, formatted.trimEnd('\n').lines())
        }
    }

    private fun disassemble(
        args: List<String>,
        workingDir: File,
    ): CliResult {
        val (file, source) =
            readScript(args, workingDir)
                ?: return CliResult(2, listOf("disasm needs an existing .rot file"))
        return when (val result = Rotlang.compile(source, registry(), optionsFor(file))) {
            is CompileResult.Failed -> CliResult(1, result.errors.map { "error: $it" })
            is CompileResult.Ok ->
                CliResult(
                    0,
                    result.module
                        .disassemble()
                        .trimEnd('\n')
                        .lines(),
                )
        }
    }

    private fun transpile(
        args: List<String>,
        workingDir: File,
    ): CliResult {
        val (file, source) =
            readScript(args, workingDir)
                ?: return CliResult(2, listOf("transpile needs an existing .rot file"))
        val objectName =
            file.nameWithoutExtension
                .replace(Regex("[^A-Za-z0-9_]"), "_")
                .replaceFirstChar { it.uppercase() } + "Script"
        val kotlin =
            KotlinTranspiler.transpileSource(
                source,
                KotlinTranspiler.Options(objectName = objectName),
            ) ?: return CliResult(1, listOf("error: cannot parse ${file.name}"))
        return CliResult(0, kotlin.trimEnd('\n').lines())
    }

    private fun testScript(
        args: List<String>,
        workingDir: File,
    ): CliResult {
        val (_, source) =
            readScript(args, workingDir)
                ?: return CliResult(2, listOf("test needs an existing .rot file"))
        val report = RotTesting.runTests(source)
        return CliResult(if (report.allPassed) 0 else 1, report.render().lines())
    }

    private fun repl(stdin: List<String>): CliResult {
        val repl = RotlangRepl(registry())
        val lines = mutableListOf<String>()
        for (input in stdin) {
            val output = repl.eval(input)
            lines += output.lines
            if (output.shouldQuit) break
        }
        return CliResult(0, lines)
    }

    private fun examples(args: List<String>): CliResult {
        val name = args.firstOrNull()
        if (name == null) {
            return CliResult(
                0,
                RotExamples.all.map { "${it.name} — ${it.title}" },
            )
        }
        val example =
            RotExamples.byName(name)
                ?: return CliResult(2, listOf("unknown example: $name"))
        val module = ScriptModule(registry())
        when (val load = module.load(example.source)) {
            is LoadResult.CompileFailed ->
                return CliResult(1, load.errors.map { "error: $it" })
            is LoadResult.RuntimeFailed ->
                return CliResult(1, module.output + "error: ${load.error.message}")
            is LoadResult.Ok -> Unit
        }
        if ("main" in module.functionNames()) {
            when (val result = module.call("main")) {
                is VmResult.Ok -> Unit
                is VmResult.Err ->
                    return CliResult(1, module.output + "error: ${result.error.message}")
            }
        }
        return CliResult(0, module.output)
    }

    private fun docs(args: List<String>): CliResult {
        val query = args.firstOrNull()?.lowercase()
        val catalog =
            RotlangStdlib
                .catalog()
                .filter {
                    query == null ||
                        query in it.name.lowercase() ||
                        query in it.summary.lowercase() ||
                        query in it.category
                }
        if (catalog.isEmpty()) return CliResult(1, listOf("no matches for '$query'"))
        return CliResult(
            0,
            catalog.map { "[${it.category}] ${it.signature} — ${it.summary}" },
        )
    }

    private fun pkg(
        args: List<String>,
        workingDir: File,
    ): CliResult {
        if (args.isEmpty()) return CliResult(2, usage())
        return when (args[0]) {
            "check" -> {
                val file = args.getOrNull(1)?.let { File(workingDir, it) }
                if (file == null || !file.isFile) {
                    CliResult(2, listOf("pkg check needs a manifest file"))
                } else {
                    val (manifest, errors) = PackageManifest.parse(file.readText())
                    if (manifest == null) {
                        CliResult(1, errors.map { "error: $it" })
                    } else {
                        CliResult(
                            0,
                            listOf(
                                "ok: ${manifest.name} ${manifest.version} " +
                                    "(${manifest.dependencies.size} dependencies)",
                            ),
                        )
                    }
                }
            }
            "resolve" -> resolvePackage(args.drop(1), workingDir)
            else -> CliResult(2, listOf("unknown pkg command: ${args[0]}") + usage())
        }
    }

    /**
     * Resolves [manifest] against a registry directory of `<name>-<version>.toml`
     * manifests each paired with a sibling `<name>-<version>.rot` source, and
     * prints the lockfile. Purely local; no network.
     */
    private fun resolvePackage(
        args: List<String>,
        workingDir: File,
    ): CliResult {
        val manifestFile = args.getOrNull(0)?.let { File(workingDir, it) }
        val registryDir = args.getOrNull(1)?.let { File(workingDir, it) }
        if (manifestFile == null ||
            !manifestFile.isFile ||
            registryDir == null ||
            !registryDir.isDirectory
        ) {
            return CliResult(2, listOf("pkg resolve needs <rot.toml> <registry-dir>"))
        }
        val parsed = PackageManifest.parse(manifestFile.readText())
        val root =
            parsed.first
                ?: return CliResult(1, parsed.second.map { "error: $it" })
        val registry = InMemoryPackageRegistry()
        registryDir
            .listFiles { file -> file.extension == "toml" }
            ?.sortedBy { it.name }
            ?.forEach { file ->
                val (manifest, _) = PackageManifest.parse(file.readText())
                if (manifest != null) {
                    val sourceFile = File(registryDir, file.nameWithoutExtension + ".rot")
                    registry.publish(
                        PackageRelease(
                            manifest,
                            if (sourceFile.isFile) sourceFile.readText() else "",
                        ),
                    )
                }
            }
        return when (val result = PackageResolver(registry).resolve(root)) {
            is ResolveResult.Conflict -> CliResult(1, listOf("conflict: ${result.explanation}"))
            is ResolveResult.Ok ->
                CliResult(0, Lockfile.render(root, result.packages).trimEnd('\n').lines())
        }
    }
}
