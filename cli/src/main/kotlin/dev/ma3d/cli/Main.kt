package dev.ma3d.cli

import java.io.File

/** Result of one CLI invocation: exit code plus lines for stdout. */
public data class CliResult(
    public val exitCode: Int,
    public val lines: List<String>,
)

/**
 * Ma3d Toolchain entry point: the command line Ma3d Studio drives and
 * that ships standalone for terminals and CI (ADR-0009).
 *
 * Commands: new / check / build / cook / run / export / lsp / doctor /
 * version / clean / info / help, plus `rot` for the Rotlang tools
 * (fmt/test/docs/examples/repl also work at the top level, and
 * `run file.rot` / `check file.rot` target a single script).
 *
 * `--json` anywhere in the arguments switches to machine-readable
 * output: exactly one JSON object on one line. Exit codes are the
 * stable contract in [ExitCodes]: 0 ok, 1 problem, 2 usage error.
 */
public object Ma3dCli {
    public fun run(
        args: List<String>,
        workingDir: File,
        stdin: List<String> = emptyList(),
    ): CliResult {
        val json = "--json" in args
        val rest = args.filter { it != "--json" }
        if (rest.isEmpty()) {
            return if (json) {
                CliResult(ExitCodes.USAGE, listOf(Help.overviewJson().render()))
            } else {
                CliResult(ExitCodes.USAGE, Help.overview())
            }
        }
        val command = rest[0]
        val commandArgs = rest.drop(1)
        // `ma3d <command> --help` for toolchain commands; rot keeps its
        // own help handling.
        if (command in Help.commandNames() &&
            command != "rot" &&
            commandArgs.any { it == "--help" || it == "-h" }
        ) {
            return CliResult(ExitCodes.OK, Help.forCommand(command) ?: Help.overview())
        }
        val result = dispatch(command, commandArgs, rest, workingDir, stdin, json)
        return finish(command, commandArgs, workingDir, json, result)
    }

    @Suppress("CyclomaticComplexMethod") // flat command dispatch table
    private fun dispatch(
        command: String,
        commandArgs: List<String>,
        rest: List<String>,
        workingDir: File,
        stdin: List<String>,
        json: Boolean,
    ): CliResult =
        when (command) {
            "new" -> ProjectCommands.newProject(commandArgs, workingDir, json)
            "check" -> scriptOrProject("check", commandArgs, workingDir, stdin, json)
            "build" -> ProjectCommands.buildProject(commandArgs, workingDir, json)
            "cook" -> ProjectCommands.cookProject(commandArgs, workingDir, json)
            "run" -> scriptOrProject("run", commandArgs, workingDir, stdin, json)
            "export" -> ExportCommand.export(commandArgs, workingDir, json)
            "lsp" -> LspCommand.run(commandArgs, workingDir, stdin)
            "doctor" -> doctor(commandArgs, workingDir, json)
            "version", "--version", "-V" -> version(json)
            "clean" -> ProjectCommands.cleanProject(commandArgs, workingDir, json)
            "lock" -> ProjectCommands.lockProject(commandArgs, workingDir, json)
            "migrate" -> ProjectCommands.migrateProject(commandArgs, workingDir, json)
            "info" -> ProjectCommands.infoProject(commandArgs, workingDir, json)
            "registry" -> Wave7Commands.registry(commandArgs, workingDir, json)
            "bundle" -> Wave7Commands.bundle(commandArgs, workingDir, json)
            "inspect" -> Wave7Commands.inspect(commandArgs, workingDir, json)
            "audit" -> Wave7Commands.audit(commandArgs, workingDir, json)
            "migrate-api" -> Wave6Commands.migrateApi(commandArgs, workingDir, json)
            "fuzz" -> Wave6Commands.fuzz(commandArgs, json)
            "completions" -> Wave8Commands.completions(commandArgs, json)
            "stats" -> Wave8Commands.stats(commandArgs, workingDir, json)
            "graph" -> Wave8Commands.graph(commandArgs, workingDir, json)
            "verify" -> Wave8Commands.verify(commandArgs, workingDir, json)
            "export-plan" -> Wave8Commands.exportPlan(commandArgs, workingDir, json)
            "templates" -> Wave8Commands.templates(commandArgs, json)
            "lint" -> Wave9Commands.lint(commandArgs, workingDir, json)
            "deps" -> Wave9Commands.deps(commandArgs, workingDir, json)
            "i18n" -> Wave9Commands.i18n(commandArgs, workingDir, json)
            "a11y" -> Wave9Commands.a11y(commandArgs, workingDir, json)
            "add-scene" -> Wave9Commands.addScene(commandArgs, workingDir, json)
            "release" -> Wave9Commands.release(commandArgs, workingDir, json)
            "rot" -> RotlangCommands.run(commandArgs, workingDir, stdin)
            "fmt", "test", "docs", "examples", "repl", "disasm", "transpile" ->
                RotlangCommands.run(rest, workingDir, stdin)
            "help", "--help", "-h" -> help(commandArgs, json)
            else -> unknown(command, json)
        }

    /** `check`/`run`: a `.rot` argument targets the script, else the project. */
    private fun scriptOrProject(
        command: String,
        commandArgs: List<String>,
        workingDir: File,
        stdin: List<String>,
        json: Boolean,
    ): CliResult =
        if (isScriptArgument(commandArgs, workingDir)) {
            RotlangCommands.run(listOf(command) + commandArgs, workingDir, stdin)
        } else if (command == "check") {
            ProjectCommands.checkProject(commandArgs, workingDir, json)
        } else {
            ProjectCommands.runProject(commandArgs, workingDir, json)
        }

    private fun finish(
        command: String,
        commandArgs: List<String>,
        workingDir: File,
        json: Boolean,
        result: CliResult,
    ): CliResult {
        // Rotlang subcommands print human lines; wrap them so --json is
        // honored uniformly across the whole toolchain surface. The
        // project form of run/check already emits structured JSON.
        val wrapJson =
            json &&
                (
                    command in ROT_COMMANDS ||
                        ((command == "run" || command == "check") && isScriptArgument(commandArgs, workingDir))
                )
        return if (wrapJson) {
            CliResult(
                result.exitCode,
                listOf(
                    jsonObj(
                        "command" to JsonValue.Str(command),
                        "ok" to JsonValue.Bool(result.exitCode == ExitCodes.OK),
                        "exitCode" to JsonValue.Num(result.exitCode.toLong()),
                        "lines" to jsonStrings(result.lines),
                    ).render(),
                ),
            )
        } else {
            result
        }
    }

    public fun usage(): String = "usage: ma3d <new|check|build|cook|run|export|lsp|doctor|version|rot> [args]"

    private val ROT_COMMANDS: Set<String> =
        setOf("rot", "fmt", "test", "docs", "examples", "repl", "disasm", "transpile")

    /**
     * `run`/`check` target a project by default, but a `.rot` argument
     * (or an existing script file) targets that single script, matching
     * `ma3d rot run|check`.
     */
    private fun isScriptArgument(
        args: List<String>,
        workingDir: File,
    ): Boolean {
        val first = args.firstOrNull { !it.startsWith("-") } ?: return false
        if (first.endsWith(".rot")) return true
        val file = ProjectLayout.resolve(workingDir, first)
        return file.isFile && file.extension == "rot"
    }

    private fun doctor(
        args: List<String>,
        workingDir: File,
        json: Boolean,
    ): CliResult {
        val options = Options.parse(args, emptyList())
        if (!options.isValid) {
            return if (json) {
                CliResult(
                    ExitCodes.USAGE,
                    listOf(
                        jsonObj(
                            "command" to JsonValue.Str("doctor"),
                            "ok" to JsonValue.Bool(false),
                            "errors" to jsonStrings(options.errors),
                        ).render(),
                    ),
                )
            } else {
                CliResult(ExitCodes.USAGE, options.errors + "run `ma3d help doctor` for usage")
            }
        }
        val dir = ProjectCommands.resolveProjectDir(options.positional.firstOrNull(), workingDir)
        return Doctor.run(dir, json)
    }

    private fun version(json: Boolean): CliResult =
        if (json) {
            CliResult(
                ExitCodes.OK,
                listOf(
                    jsonObj(
                        "command" to JsonValue.Str("version"),
                        "ok" to JsonValue.Bool(true),
                        "toolchain" to Toolchain.versionJson(),
                    ).render(),
                ),
            )
        } else {
            CliResult(ExitCodes.OK, Toolchain.versionLines())
        }

    private fun help(
        args: List<String>,
        json: Boolean,
    ): CliResult {
        val topic = args.firstOrNull()
        if (topic == null) {
            return if (json) {
                CliResult(ExitCodes.OK, listOf(Help.overviewJson().render()))
            } else {
                CliResult(ExitCodes.OK, Help.overview() + RotlangCommands.usage())
            }
        }
        val lines =
            Help.forCommand(topic)
                ?: return unknown(topic, json)
        return if (json) {
            CliResult(
                ExitCodes.OK,
                listOf(
                    jsonObj(
                        "command" to JsonValue.Str("help"),
                        "ok" to JsonValue.Bool(true),
                        "topic" to JsonValue.Str(topic),
                        "lines" to jsonStrings(lines),
                    ).render(),
                ),
            )
        } else {
            CliResult(ExitCodes.OK, lines)
        }
    }

    private fun unknown(
        command: String,
        json: Boolean,
    ): CliResult {
        val suggestion = Help.suggest(command)
        if (json) {
            return CliResult(
                ExitCodes.USAGE,
                listOf(
                    jsonObj(
                        "command" to JsonValue.Str(command),
                        "ok" to JsonValue.Bool(false),
                        "errors" to jsonStrings(listOf("unknown command: $command")),
                        "suggestion" to (suggestion?.let { JsonValue.Str(it) } ?: JsonValue.Null),
                    ).render(),
                ),
            )
        }
        val lines = mutableListOf("unknown command: $command")
        if (suggestion != null) lines += "did you mean `ma3d $suggestion`?"
        lines += usage()
        lines += "run `ma3d help` for all commands"
        return CliResult(ExitCodes.USAGE, lines)
    }
}

public fun main(args: Array<String>) {
    // `ma3d lsp` (or `ma3d rot lsp`) is a streaming stdio protocol, not
    // a line-oriented command: hand it the raw streams. --json is
    // meaningless there (the protocol is JSON-RPC) and is ignored.
    val positional = args.filter { it != "--json" }
    if ((
            positional.firstOrNull() == "lsp" ||
                (positional.firstOrNull() == "rot" && positional.getOrNull(1) == "lsp")
        ) &&
        positional.none { it.startsWith("--print-client-config") }
    ) {
        val lspArgs = if (positional.first() == "rot") positional.drop(2) else positional.drop(1)
        val options = Options.parse(lspArgs, LspCommand.specs)
        if (!options.isValid || options.positional.isNotEmpty()) {
            (options.errors + "run `ma3d help lsp` for usage").forEach { System.err.println(it) }
            kotlin.system.exitProcess(ExitCodes.USAGE)
        }
        val workingDir = File(System.getProperty("user.dir"))
        val logFile = options.value("log-file")?.let { ProjectLayout.resolve(workingDir, it) }
        val log: (String) -> Unit =
            if (logFile != null) {
                LspStdio.fileLog(logFile)
            } else {
                { line -> System.err.println("rotlang-lsp: $line") }
            }
        kotlin.system.exitProcess(LspStdio.run(System.`in`, System.out, log))
    }
    val stdin =
        if (args.any { it == "repl" }) {
            generateSequence { readlnOrNull() }.toList()
        } else {
            emptyList()
        }
    val result = Ma3dCli.run(args.toList(), File(System.getProperty("user.dir")), stdin)
    result.lines.forEach(::println)
    if (result.exitCode != 0) kotlin.system.exitProcess(result.exitCode)
}
