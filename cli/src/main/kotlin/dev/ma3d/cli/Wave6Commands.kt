package dev.ma3d.cli

import dev.ma3d.assets.RegistryIndex
import dev.ma3d.content.ImporterFuzzTargets
import dev.ma3d.content.ImporterFuzzer
import java.io.File

/**
 * Wave-6 toolchain commands wiring the registry, API-migration and
 * importer-fuzz models into the CLI surface Studio and CI drive:
 *
 * - `ma3d registry search <query> [--index <file>]` searches a registry
 *   index file (the open registry's text format; no network, no store).
 * - `ma3d migrate-api <file.rot> [--from <v>] [--to <v>] [--write]`
 *   applies the built-in 0.x migration catalogue (semver: breaking in
 *   0.x always ships a migration).
 * - `ma3d fuzz [--iterations <n>] [--seed <n>] [target]` runs the
 *   deterministic importer fuzzer over the built-in targets.
 */
public object Wave6Commands {
    public val registrySpecs: List<OptionSpec> =
        listOf(
            OptionSpec("index", takesValue = true, valueName = "FILE", help = "registry index text file"),
        )

    public val migrateApiSpecs: List<OptionSpec> =
        listOf(
            OptionSpec("from", takesValue = true, valueName = "VERSION", help = "migrate from this API version"),
            OptionSpec("to", takesValue = true, valueName = "VERSION", help = "migrate to this API version"),
            OptionSpec("write", help = "write the migrated source back to the file"),
        )

    public val fuzzSpecs: List<OptionSpec> =
        listOf(
            OptionSpec("iterations", takesValue = true, valueName = "N", help = "mutations per target"),
            OptionSpec("seed", takesValue = true, valueName = "N", help = "deterministic fuzz seed"),
        )

    public fun registry(
        args: List<String>,
        workingDir: File,
        json: Boolean,
    ): CliResult {
        val sub = args.firstOrNull()
        if (sub != "search") {
            return usage(json, "registry", "usage: ma3d registry search <query> [--index <file>]")
        }
        val parsed = Options.parse(args.drop(1), registrySpecs)
        if (!parsed.isValid || parsed.positional.isEmpty()) {
            return usage(json, "registry", "usage: ma3d registry search <query> [--index <file>]")
        }
        val query = parsed.positional.joinToString(" ")
        val indexFile = parsed.value("index")?.let { File(workingDir, it) }
        val index =
            if (indexFile == null) {
                RegistryIndex(emptyMap())
            } else if (!indexFile.isFile) {
                return failure(json, "registry", "index file not found: ${indexFile.path}")
            } else {
                try {
                    RegistryIndex.parseText(indexFile.readText())
                } catch (error: IllegalArgumentException) {
                    return failure(json, "registry", "invalid registry index: ${error.message}")
                }
            }
        val results = index.search(query)
        val lines =
            if (results.isEmpty()) {
                listOf("no packages match '$query' (${index.packages.size} packages in index)")
            } else {
                results.map { entry ->
                    val yanked = if (entry.yanked) " (yanked)" else ""
                    "${entry.coordinate()}$yanked — ${entry.description} [${entry.license}]"
                }
            }
        return ok(json, "registry", lines, "results" to JsonValue.Num(results.size.toLong()))
    }

    public fun migrateApi(
        args: List<String>,
        workingDir: File,
        json: Boolean,
    ): CliResult {
        val parsed = Options.parse(args, migrateApiSpecs)
        val path = parsed.positional.firstOrNull()
        if (!parsed.isValid || path == null) {
            return usage(json, "migrate-api", "usage: ma3d migrate-api <file.rot> [--from <v>] [--to <v>] [--write]")
        }
        val file = File(workingDir, path)
        if (!file.isFile) return failure(json, "migrate-api", "file not found: ${file.path}")
        val from = parsed.valueOr("from", "0.1.0")
        val to = parsed.valueOr("to", "0.5.0")
        val result = ApiMigrator.migrate(file.readText(), BuiltinMigrations.ALL, from, to)
        val wrote = parsed.hasFlag("write") && result.changes.isNotEmpty()
        if (wrote) file.writeText(result.source)
        val lines = mutableListOf("migrate-api $path: $from -> $to, ${result.summary()}")
        lines += result.changes.map { "  ${it.rule.description} at line ${it.line}: ${it.before} -> ${it.after}" }
        lines += result.warnings.map { "  warning: $it" }
        lines += if (wrote) "written back to $path" else "dry run (pass --write to apply)"
        return ok(json, "migrate-api", lines, "changes" to JsonValue.Num(result.changes.size.toLong()))
    }

    public fun fuzz(
        args: List<String>,
        json: Boolean,
    ): CliResult {
        val parsed = Options.parse(args, fuzzSpecs)
        if (!parsed.isValid) {
            return usage(json, "fuzz", "usage: ma3d fuzz [--iterations <n>] [--seed <n>] [target]")
        }
        val iterations = parsed.intValue("iterations") ?: 500
        val seed = parsed.value("seed")?.toLongOrNull() ?: 0x4D413344L
        if (iterations <= 0) return usage(json, "fuzz", "--iterations must be positive")
        val targets = ImporterFuzzTargets.all()
        val only = parsed.positional.firstOrNull()
        if (only != null && only !in targets) {
            return usage(json, "fuzz", "unknown fuzz target '$only' (known: ${targets.keys.joinToString(", ")})")
        }
        val lines = mutableListOf<String>()
        var crashes = 0
        for ((name, target) in targets) {
            if (only != null && name != only) continue
            val report = ImporterFuzzer.fuzz(name, target.first, iterations, seed, importer = target.second)
            crashes += report.crashes.size
            lines += report.summary()
        }
        val exit = if (crashes == 0) ExitCodes.OK else ExitCodes.FAILURE
        return result(json, "fuzz", exit, lines, "crashes" to JsonValue.Num(crashes.toLong()))
    }

    private fun ok(
        json: Boolean,
        command: String,
        lines: List<String>,
        extra: Pair<String, JsonValue>,
    ): CliResult = result(json, command, ExitCodes.OK, lines, extra)

    private fun failure(
        json: Boolean,
        command: String,
        message: String,
    ): CliResult = result(json, command, ExitCodes.FAILURE, listOf(message), "error" to JsonValue.Str(message))

    private fun usage(
        json: Boolean,
        command: String,
        message: String,
    ): CliResult = result(json, command, ExitCodes.USAGE, listOf(message), "error" to JsonValue.Str(message))

    private fun result(
        json: Boolean,
        command: String,
        exit: Int,
        lines: List<String>,
        extra: Pair<String, JsonValue>,
    ): CliResult =
        if (json) {
            CliResult(
                exit,
                listOf(
                    jsonObj(
                        "command" to JsonValue.Str(command),
                        "ok" to JsonValue.Bool(exit == ExitCodes.OK),
                        "exitCode" to JsonValue.Num(exit.toLong()),
                        extra,
                        "lines" to jsonStrings(lines),
                    ).render(),
                ),
            )
        } else {
            CliResult(exit, lines)
        }
}
