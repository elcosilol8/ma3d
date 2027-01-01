package dev.ma3d.cli

import dev.ma3d.rotlang.aot.AotEntry
import dev.ma3d.rotlang.aot.RotlangAot
import java.io.File

/**
 * `ma3d export` / `ma3d rot export`: AOT-export a project entry script
 * or a single `.rot` file to a native library (or standalone binary)
 * through [AotExportEngine]. See that class for the packaging layout
 * and the missing-rustc contract (E602, generated crate still written).
 */
internal object ExportCommand {
    val specs: List<OptionSpec> =
        listOf(
            OptionSpec(
                "output",
                takesValue = true,
                shortName = 'o',
                valueName = "DIR",
                help = "output directory (default <project>/build/export/<target>)",
            ),
            OptionSpec(
                "target",
                takesValue = true,
                valueName = "TARGET",
                help = "host|linux|windows|macos (default host; cross needs rustup target add)",
            ),
            OptionSpec(
                "profile",
                takesValue = true,
                valueName = "PROFILE",
                help = "debug|release (default release; ma3d.rot profile names also work)",
            ),
            OptionSpec(
                "entry",
                takesValue = true,
                valueName = "ENTRY",
                help = "library (cdylib + C ABI, default) | main (standalone binary) | initializer",
            ),
            OptionSpec(
                "crate-name",
                takesValue = true,
                valueName = "NAME",
                help = "Rust crate / artifact base name (default: from project or script name)",
            ),
            OptionSpec(
                "rustc",
                takesValue = true,
                valueName = "PATH",
                help = "rustc executable (default: \$RUSTC, PATH, ~/.cargo/bin)",
            ),
            OptionSpec("emit-only", help = "generate the Rust crate only; do not invoke rustc"),
            OptionSpec("clean-generated", help = "delete src/ and Cargo.toml after a successful compile"),
            OptionSpec(
                "verify",
                takesValue = true,
                valueName = "DIR",
                help = "verify an existing export directory against its export-report.json",
            ),
        )

    fun export(
        args: List<String>,
        workingDir: File,
        json: Boolean,
        engine: AotExportEngine = AotExportEngine(),
    ): CliResult {
        val options = Options.parse(args, specs)
        if (!options.isValid) return usageError(options.errors, json)
        options.value("verify")?.let { verifyDir ->
            if (options.positional.isNotEmpty()) {
                return usageError(listOf("--verify takes no project/script argument"), json)
            }
            return verify(ProjectLayout.resolve(workingDir, verifyDir), json)
        }
        if (options.positional.size > 1) {
            return usageError(listOf("export takes at most one project directory or .rot file"), json)
        }
        val targetId = options.valueOr("target", ExportTarget.HOST.id)
        val target =
            ExportTarget.byId(targetId)
                ?: return usageError(
                    listOf("unknown --target '$targetId' (available: ${ExportTarget.ids().joinToString(", ")})"),
                    json,
                )
        val entry =
            when (options.valueOr("entry", "library").lowercase()) {
                "library" -> AotEntry.LIBRARY
                "main" -> AotEntry.INITIALIZER_AND_MAIN
                "initializer" -> AotEntry.INITIALIZER_ONLY
                else ->
                    return usageError(
                        listOf("unknown --entry '${options.value("entry")}' (library|main|initializer)"),
                        json,
                    )
            }
        val subject = resolveSubject(options.positional.firstOrNull(), workingDir, json)
        val resolved =
            when (subject) {
                is Subject.Failed -> return subject.result
                is Subject.Resolved -> subject
            }
        val profile =
            resolveProfile(options.value("profile"), resolved.projectProfileOptimize)
                ?: return usageError(
                    listOf("unknown --profile '${options.value("profile")}' (debug|release or a ma3d.rot profile)"),
                    json,
                )
        val crateName = options.value("crate-name") ?: AotExportEngine.crateNameFor(resolved.displayName)
        if (!AotExportEngine.isValidCrateName(crateName)) {
            return usageError(listOf("invalid --crate-name '$crateName' (letters, digits, '_', starting with a letter)"), json)
        }
        val outputDir =
            options.value("output")?.let { ProjectLayout.resolve(workingDir, it) }
                ?: File(resolved.baseDir, "build/export/${target.resolved().id}")
        val request =
            AotExportRequest(
                sourceName = resolved.sourceName,
                sourceText = resolved.sourceText,
                crateName = crateName,
                entry = entry,
                profile = profile,
                target = target,
                outputDir = outputDir,
                rustcPath = options.value("rustc"),
                emitOnly = options.hasFlag("emit-only"),
                cleanGenerated = options.hasFlag("clean-generated"),
            )
        val result = engine.export(request)
        return render(result, request, json)
    }

    private fun verify(
        exportDir: File,
        json: Boolean,
    ): CliResult {
        val verification = AotExportVerifier.verify(exportDir)
        val exit = if (verification.ok) ExitCodes.OK else ExitCodes.FAILURE
        if (json) {
            return CliResult(
                exit,
                listOf(
                    jsonObj(
                        "command" to JsonValue.Str("export"),
                        "verify" to JsonValue.Bool(true),
                        "ok" to JsonValue.Bool(verification.ok),
                        "exportDir" to JsonValue.Str(exportDir.path),
                        "crateName" to
                            (verification.crateName?.let { JsonValue.Str(it) } ?: JsonValue.Null),
                        "artifact" to
                            (verification.artifactFile?.let { JsonValue.Str(it.path) } ?: JsonValue.Null),
                        "diagnostics" to JsonValue.Arr(verification.diagnostics.map { it.toJson() }),
                    ).render(),
                ),
            )
        }
        return CliResult(exit, verification.diagnostics.map { it.render() })
    }

    private sealed interface Subject {
        data class Resolved(
            val displayName: String,
            val sourceName: String,
            val sourceText: String,
            val baseDir: File,
            val projectProfileOptimize: Map<String, Int>,
        ) : Subject

        data class Failed(
            val result: CliResult,
        ) : Subject
    }

    private fun resolveSubject(
        argument: String?,
        workingDir: File,
        json: Boolean,
    ): Subject {
        val candidate = argument?.let { ProjectLayout.resolve(workingDir, it) }
        if (candidate != null && candidate.isFile && candidate.extension == "rot") {
            return Subject.Resolved(
                displayName = candidate.nameWithoutExtension,
                sourceName = candidate.path,
                sourceText = candidate.readText(),
                baseDir = candidate.absoluteFile.parentFile ?: workingDir,
                projectProfileOptimize = emptyMap(),
            )
        }
        val dir = ProjectCommands.resolveProjectDir(argument, workingDir)
        val (project, diagnostics) = ProjectCommands.validate(dir)
        if (project == null || diagnostics.hasErrors) {
            return Subject.Failed(checkFailure(dir, diagnostics, json))
        }
        val profiles =
            project.projectFile?.profiles?.associate { it.name to it.optimize } ?: emptyMap()
        return Subject.Resolved(
            displayName = project.name,
            sourceName = project.descriptor.entry,
            sourceText = project.entryFile().readText(),
            baseDir = dir,
            projectProfileOptimize = profiles,
        )
    }

    /**
     * `--profile debug|release` maps directly; a ma3d.rot profile name
     * maps by its optimize level (0 = debug, anything above = release),
     * so `ma3d export --profile release` and a custom profile both work.
     */
    private fun resolveProfile(
        requested: String?,
        projectProfiles: Map<String, Int>,
    ): ExportProfile? {
        if (requested == null) return ExportProfile.RELEASE
        ExportProfile.byId(requested)?.let { return it }
        val optimize = projectProfiles[requested] ?: return null
        return if (optimize <= 0) ExportProfile.DEBUG else ExportProfile.RELEASE
    }

    private fun render(
        result: AotExportResult,
        request: AotExportRequest,
        json: Boolean,
    ): CliResult {
        val exit = if (result.ok) ExitCodes.OK else ExitCodes.FAILURE
        if (json) {
            return CliResult(
                exit,
                listOf(
                    jsonObj(
                        "command" to JsonValue.Str("export"),
                        "ok" to JsonValue.Bool(result.ok),
                        "crateName" to JsonValue.Str(request.crateName),
                        "target" to JsonValue.Str(request.target.resolved().id),
                        "profile" to JsonValue.Str(request.profile.id),
                        "emitOnly" to JsonValue.Bool(request.emitOnly),
                        "outputDir" to JsonValue.Str(result.outputDir.path),
                        "artifact" to (result.artifactFile?.let { JsonValue.Str(it.path) } ?: JsonValue.Null),
                        "artifactBytes" to JsonValue.Num(result.artifactFile?.length() ?: 0),
                        "report" to (result.reportFile?.let { JsonValue.Str(it.path) } ?: JsonValue.Null),
                        "generatedFiles" to jsonStrings(result.generatedFiles.map { it.path }),
                        "rustcVersion" to (result.rustcVersion?.let { JsonValue.Str(it) } ?: JsonValue.Null),
                        "functions" to jsonStrings(result.functions),
                        "diagnostics" to JsonValue.Arr(result.diagnostics.map { it.toJson() }),
                    ).render(),
                ),
            )
        }
        val lines = result.diagnostics.renderLines().toMutableList()
        if (result.ok && request.emitOnly) {
            lines += "generated AOT crate for ${request.crateName} in ${result.outputDir.path} (emit-only)"
            lines += "compile it with: cargo build --${request.profile.id} (inside ${result.outputDir.path})"
        } else if (result.ok && result.artifactFile != null) {
            lines +=
                "exported ${request.crateName}: ${result.artifactFile.path} " +
                "(${result.artifactFile.length()} bytes, ${request.target.resolved().id}/${request.profile.id})"
            result.rustcVersion?.let { lines += "rustc: $it" }
        } else {
            lines += "export failed: ${result.diagnostics.count { it.severity == Severity.ERROR }} error(s)"
            lines += "AOT subset: ${RotlangAot.subsetSummary}"
        }
        result.reportFile?.let { lines += "report: ${it.path}" }
        return CliResult(exit, lines)
    }

    private fun List<Diagnostic>.renderLines(): List<String> = map { it.render() }

    private fun usageError(
        errors: List<String>,
        json: Boolean,
    ): CliResult =
        if (json) {
            CliResult(
                ExitCodes.USAGE,
                listOf(
                    jsonObj(
                        "command" to JsonValue.Str("export"),
                        "ok" to JsonValue.Bool(false),
                        "errors" to jsonStrings(errors),
                    ).render(),
                ),
            )
        } else {
            CliResult(ExitCodes.USAGE, errors + "run `ma3d help export` for usage")
        }

    private fun checkFailure(
        dir: File,
        diagnostics: Diagnostics,
        json: Boolean,
    ): CliResult {
        if (json) {
            return CliResult(
                ExitCodes.FAILURE,
                listOf(
                    jsonObj(
                        "command" to JsonValue.Str("export"),
                        "ok" to JsonValue.Bool(false),
                        "path" to JsonValue.Str(dir.path),
                        "diagnostics" to diagnostics.toJson(),
                    ).render(),
                ),
            )
        }
        return CliResult(
            ExitCodes.FAILURE,
            diagnostics.renderLines() + "export failed: project does not validate (${diagnostics.summary()})",
        )
    }
}

/**
 * `ma3d lsp`: the Rotlang language server over stdio. In the streaming
 * entry point ([LspStdio]) this never returns until the client exits;
 * through [Ma3dCli.run] each stdin line is one JSON-RPC message and
 * each output line is one response, which is how tests and Studio's
 * embedded harness drive it.
 */
internal object LspCommand {
    val specs: List<OptionSpec> =
        listOf(
            OptionSpec("stdio", help = "speak LSP over stdin/stdout (the default and only transport)"),
            OptionSpec(
                "print-client-config",
                takesValue = true,
                valueName = "EDITOR",
                help = "print LSP client configuration for vscode|neovim|helix|jetbrains and exit",
            ),
            OptionSpec(
                "log-file",
                takesValue = true,
                valueName = "FILE",
                help = "append server log lines to FILE instead of stderr (local only)",
            ),
        )

    fun run(
        args: List<String>,
        workingDir: File,
        stdin: List<String>,
    ): CliResult {
        val options = Options.parse(args, specs)
        if (!options.isValid) {
            return CliResult(ExitCodes.USAGE, options.errors + "run `ma3d help lsp` for usage")
        }
        if (options.positional.isNotEmpty()) {
            return CliResult(ExitCodes.USAGE, listOf("lsp takes no positional arguments", "run `ma3d help lsp` for usage"))
        }
        options.value("print-client-config")?.let { editor ->
            val config =
                LspClientConfig.forEditor(editor)
                    ?: return CliResult(
                        ExitCodes.USAGE,
                        listOf(
                            "unknown editor '$editor' (available: ${LspClientConfig.EDITORS.joinToString(", ")})",
                            "run `ma3d help lsp` for usage",
                        ),
                    )
            return CliResult(ExitCodes.OK, config)
        }
        val logFile = options.value("log-file")?.let { ProjectLayout.resolve(workingDir, it) }
        val log: (String) -> Unit =
            if (logFile != null) LspStdio.fileLog(logFile) else { line -> System.err.println("rotlang-lsp: $line") }
        val session = LspSession(log = log)
        val outputs = mutableListOf<String>()
        for (line in stdin) {
            if (line.isBlank()) continue
            outputs += session.handle(line)
            if (session.exitRequested) break
        }
        return CliResult(session.exitCode, outputs)
    }
}

/**
 * Ready-to-paste LSP client configuration per editor, so pointing an
 * editor at `ma3d lsp` is copy-paste instead of protocol research.
 * Every snippet registers the `.rot` filetype and launches the same
 * stdio server; nothing here phones home (ADR-0027).
 */
internal object LspClientConfig {
    val EDITORS: List<String> = listOf("vscode", "neovim", "helix", "jetbrains")

    fun forEditor(editor: String): List<String>? =
        when (editor.lowercase()) {
            "vscode" -> vscode()
            "neovim" -> neovim()
            "helix" -> helix()
            "jetbrains" -> jetbrains()
            else -> null
        }

    private fun vscode(): List<String> =
        listOf(
            "// .vscode/settings.json — Rotlang via the Ma3d Toolchain LSP.",
            "// Requires a generic LSP client extension (e.g. 'LSP' by",
            "// semanticart) or the future Ma3d Studio extension; the server",
            "// command and file association are the contract.",
            "{",
            "  \"files.associations\": { \"*.rot\": \"rotlang\" },",
            "  \"rotlang.languageServer.command\": \"ma3d\",",
            "  \"rotlang.languageServer.args\": [\"lsp\", \"--stdio\"],",
            "  \"editor.semanticHighlighting.enabled\": true,",
            "  \"[rotlang]\": {",
            "    \"editor.tabSize\": 4,",
            "    \"editor.formatOnSave\": true",
            "  }",
            "}",
        )

    private fun neovim(): List<String> =
        listOf(
            "-- init.lua — Rotlang via the Ma3d Toolchain LSP (nvim-lspconfig style).",
            "vim.filetype.add({ extension = { rot = 'rotlang' } })",
            "",
            "vim.api.nvim_create_autocmd('FileType', {",
            "  pattern = 'rotlang',",
            "  callback = function(args)",
            "    vim.lsp.start({",
            "      name = 'rotlang-lsp',",
            "      cmd = { 'ma3d', 'lsp', '--stdio' },",
            "      root_dir = vim.fs.root(args.buf, { 'ma3d.rot', 'ma3d.project', '.git' }),",
            "    })",
            "  end,",
            "})",
        )

    private fun helix(): List<String> =
        listOf(
            "# ~/.config/helix/languages.toml — Rotlang via the Ma3d Toolchain LSP.",
            "[[language]]",
            "name = \"rotlang\"",
            "scope = \"source.rotlang\"",
            "file-types = [\"rot\"]",
            "roots = [\"ma3d.rot\", \"ma3d.project\"]",
            "language-servers = [\"rotlang-lsp\"]",
            "auto-format = true",
            "",
            "[language-server.rotlang-lsp]",
            "command = \"ma3d\"",
            "args = [\"lsp\", \"--stdio\"]",
        )

    private fun jetbrains(): List<String> =
        listOf(
            "JetBrains IDEs (IntelliJ IDEA / Android Studio) — Rotlang LSP:",
            "",
            "1. Install the free 'LSP4IJ' plugin (Red Hat) from the Marketplace,",
            "   or use the IDE's built-in LSP support where available.",
            "2. Settings -> Languages & Frameworks -> Language Servers -> +",
            "   Name: rotlang-lsp",
            "   Command: ma3d lsp --stdio",
            "   File pattern: *.rot",
            "3. Associate *.rot with the Rotlang file type if prompted.",
            "",
            "The server provides diagnostics, completion, hover, definition,",
            "references, rename, formatting, symbols and inlay hints.",
            "Gradle projects: apply the dev.ma3d plugin for build/run/export",
            "tasks in the Gradle tool window (see build-logic/README.md).",
        )
}
