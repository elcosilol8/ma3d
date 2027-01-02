package dev.ma3d.cli

/**
 * Help texts for the Ma3d Toolchain. `ma3d help` lists every command;
 * `ma3d help <command>` (or `ma3d <command> --help`) prints the full
 * usage, options and examples. The same texts back Ma3d Studio's
 * command palette descriptions, so they live in one place.
 */
internal object Help {
    data class CommandHelp(
        val name: String,
        val summary: String,
        val usage: String,
        val options: List<OptionSpec>,
        val details: List<String>,
        val examples: List<String>,
    )

    val commands: List<CommandHelp> =
        listOf(
            CommandHelp(
                name = "new",
                summary = "create a new Ma3d project from a template",
                usage = "ma3d new <name> [--template <id>] [--force]",
                options = ProjectCommands.newSpecs,
                details =
                    listOf(
                        "Templates: " +
                            ProjectTemplate.entries.joinToString("; ") {
                                "${it.id} — ${it.description}"
                            },
                        "The project is created in ./<name> with ma3d.project, rot.toml,",
                        "scripts/, assets/, tests/ and a README. It checks, cooks and",
                        "runs immediately, and opens directly in Ma3d Studio.",
                    ),
                examples = listOf("ma3d new my-game", "ma3d new my-game --template 3d"),
            ),
            CommandHelp(
                name = "check",
                summary = "validate a project and compile every Rotlang script",
                usage = "ma3d check [project-dir] [--strict]",
                options = ProjectCommands.checkSpecs,
                details =
                    listOf(
                        "Validates the descriptor, layout, rot.toml manifest and compiles",
                        "all scripts under scripts/ and tests/. Every problem is reported",
                        "in one pass with a stable diagnostic code (E1xx layout, E2xx",
                        "descriptor, E3xx scripts, E4xx package, Wxxx warnings).",
                        "With no directory, the project is discovered upward from here.",
                    ),
                examples = listOf("ma3d check", "ma3d check my-game --strict --json"),
            ),
            CommandHelp(
                name = "build",
                summary = "check + cook + distributable .ma3dpak and build report",
                usage = "ma3d build [project-dir] [--output <dir>] [--strict]",
                options = ProjectCommands.buildSpecs,
                details =
                    listOf(
                        "Produces build/<name>.ma3dpak (descriptor, manifest, scripts and",
                        "assets, deduplicated and hash-verified) and build/build-report.json.",
                        "Builds are deterministic: same input tree, same bytes, same hash.",
                    ),
                examples = listOf("ma3d build", "ma3d build my-game --output dist"),
            ),
            CommandHelp(
                name = "cook",
                summary = "cook assets and scripts into cooked/ (manifest + package)",
                usage = "ma3d cook [project-dir] [--clean]",
                options = ProjectCommands.cookSpecs,
                details =
                    listOf(
                        "Writes cooked/manifest.txt (content hash per asset and script,",
                        "sorted) and cooked/package.ma3dpak. Cooking the same tree twice",
                        "is byte-identical; the package is read back and verified.",
                    ),
                examples = listOf("ma3d cook", "ma3d cook my-game --clean"),
            ),
            CommandHelp(
                name = "run",
                summary = "run a project's entry script (or a single .rot file)",
                usage = "ma3d run [project-dir] [--frames <n>] [--dt <seconds>]",
                options = ProjectCommands.runSpecs,
                details =
                    listOf(
                        "Loads the entry script with the full Rotlang standard library,",
                        "calls main(), then optionally steps update(dt) for --frames",
                        "fixed frames (default dt 1/60) — deterministic headless play.",
                        "`ma3d run file.rot [function]` runs a single script instead.",
                    ),
                examples =
                    listOf(
                        "ma3d run",
                        "ma3d run my-game --frames 600",
                        "ma3d run scripts/main.rot",
                    ),
            ),
            CommandHelp(
                name = "export",
                summary = "AOT export: Rotlang -> Rust -> native library (.so/.dll/.dylib)",
                usage = "ma3d export [project-dir|file.rot] [--target host|linux|windows|macos]",
                options = ExportCommand.specs,
                details =
                    listOf(
                        "Generates a Rust crate from the entry script with the AOT",
                        "backend (ADR-0013), compiles it with rustc into",
                        "build/export/<target>/ (lib<name>.so, <name>.dll or",
                        "lib<name>.dylib; --entry main makes a standalone binary),",
                        "and writes the C header, EXPORT.md and export-report.json",
                        "with hashes and the exact rustc command. Without rustc the",
                        "crate is still generated and the command fails with E602",
                        "plus install guidance; --emit-only generates without",
                        "compiling (compile later with cargo, e.g. in CI). Cross",
                        "targets need `rustup target add <triple>` first.",
                        "`ma3d export --verify <dir>` re-hashes an export against",
                        "its report (E604 on mismatch).",
                    ),
                examples =
                    listOf(
                        "ma3d export",
                        "ma3d export my-game --target windows --profile release",
                        "ma3d export scripts/main.rot --emit-only --output dist/aot",
                    ),
            ),
            CommandHelp(
                name = "lsp",
                summary = "Rotlang language server over stdio (LSP for editors)",
                usage = "ma3d lsp [--stdio] [--log-file <file>]",
                options = LspCommand.specs,
                details =
                    listOf(
                        "Speaks the Language Server Protocol on stdin/stdout:",
                        "initialize, incremental didOpen/didChange/didClose with",
                        "publishDiagnostics, completion, hover, definition,",
                        "references, rename, formatting, document symbols,",
                        "signature help, semantic tokens, folding, inlay hints",
                        "and pull diagnostics. Point any LSP client at",
                        "`ma3d lsp` for .rot files. Logs go to stderr (or",
                        "--log-file), never stdout; everything is local, zero",
                        "telemetry (ADR-0027). Also available as `ma3d rot lsp`.",
                        "`--print-client-config vscode|neovim|helix|jetbrains`",
                        "prints ready-to-paste editor configuration.",
                    ),
                examples = listOf("ma3d lsp", "ma3d lsp --log-file build/lsp.log"),
            ),
            CommandHelp(
                name = "doctor",
                summary = "check the environment: JDK, project, Android SDK, disk",
                usage = "ma3d doctor [project-dir]",
                options = emptyList(),
                details =
                    listOf(
                        "Reports [ok]/[warn]/[fail]/[info] per check, including rustc",
                        "for `ma3d export` (a warning when missing). Fails (exit 1) only",
                        "on problems that block the toolchain; a missing Android SDK is a",
                        "warning because it only affects the android-app runtime build.",
                    ),
                examples = listOf("ma3d doctor", "ma3d doctor --json"),
            ),
            CommandHelp(
                name = "version",
                summary = "print toolchain, Studio and runtime versions",
                usage = "ma3d version",
                options = emptyList(),
                details = listOf("Also available as `ma3d --version` / `ma3d -V`."),
                examples = listOf("ma3d version", "ma3d --version --json"),
            ),
            CommandHelp(
                name = "clean",
                summary = "remove cooked/ and build/ outputs of a project",
                usage = "ma3d clean [project-dir]",
                options = ProjectCommands.cleanSpecs,
                details =
                    listOf(
                        "Only runs inside a directory holding ma3d.project, and only",
                        "ever deletes the cooked/ and build/ output directories.",
                    ),
                examples = listOf("ma3d clean", "ma3d clean my-game"),
            ),
            CommandHelp(
                name = "info",
                summary = "describe a project: name, entry, script/asset counts",
                usage = "ma3d info [project-dir]",
                options = ProjectCommands.infoSpecs,
                details = listOf("Machine-readable with --json for Studio and CI."),
                examples = listOf("ma3d info", "ma3d info my-game --json"),
            ),
            CommandHelp(
                name = "lock",
                summary = "generate ma3d.lock pinning ma3d.rot dependencies",
                usage = "ma3d lock [project-dir]",
                options = emptyList(),
                details =
                    listOf(
                        "ma3d.lock is generated, never hand-edited (ADR-0011). It pins",
                        "the Rotlang dependencies declared in ma3d.rot plus a content",
                        "hash of ma3d.rot, so `ma3d check` can warn when it is stale.",
                        "Build regenerates it too.",
                    ),
                examples = listOf("ma3d lock", "ma3d lock my-game --json"),
            ),
            CommandHelp(
                name = "migrate",
                summary = "migrate/generate ma3d.rot at the current schema",
                usage = "ma3d migrate [project-dir]",
                options = emptyList(),
                details =
                    listOf(
                        "Rewrites an older ma3d.rot canonically at the current schema,",
                        "or generates ma3d.rot from a legacy ma3d.project descriptor.",
                        "Also refreshes ma3d.lock.",
                    ),
                examples = listOf("ma3d migrate", "ma3d migrate my-game"),
            ),
            CommandHelp(
                name = "rot",
                summary = "Rotlang language tools: run/check/fmt/test/repl/pkg/...",
                usage = "ma3d rot <command> [args]",
                options = emptyList(),
                details =
                    listOf(
                        "run, check, fmt, disasm, transpile, test, repl, examples,",
                        "docs and pkg. `ma3d rot help` lists them; fmt/test/docs/",
                        "examples/repl also work at the top level.",
                    ),
                examples = listOf("ma3d rot run scripts/main.rot", "ma3d rot docs clamp"),
            ),
            CommandHelp(
                name = "registry",
                summary = "open Rotlang package registry: search/resolve/verify/info",
                usage = "ma3d registry <search|resolve|verify|info> ...",
                options = Wave7Commands.registryResolveSpecs,
                details =
                    listOf(
                        "Works against a registry index file (ma3d-registry/1 text",
                        "format, servable as static HTTPS files). resolve pins into",
                        "ma3d.lock; verify checks a signed package with Ed25519.",
                        "Open registry first, paid asset store later; nothing is",
                        "published to Maven.",
                    ),
                examples =
                    listOf(
                        "ma3d registry search pathfinding --index registry.txt",
                        "ma3d registry resolve pathfinding@^1.0 --index registry.txt --write",
                        "ma3d registry verify pathfinding.ma3dpak",
                    ),
            ),
            CommandHelp(
                name = "bundle",
                summary = "verify a deterministic export bundle",
                usage = "ma3d bundle verify <bundle.zip>",
                options = Wave7Commands.bundleSpecs,
                details =
                    listOf(
                        "Checks sorted entries, safe paths and manifest.txt",
                        "SHA-256 hashes, so CI can prove two exports identical.",
                    ),
                examples = listOf("ma3d bundle verify build/game.zip"),
            ),
            CommandHelp(
                name = "inspect",
                summary = "inspect one asset the way the cooker sees it",
                usage = "ma3d inspect <asset-file>",
                options = Wave7Commands.inspectSpecs,
                details =
                    listOf(
                        "Ogg Vorbis decode stats, EXR (tiled/PIZ) channels and",
                        "ranges, KTX2 format/supercompression, signed packages.",
                    ),
                examples = listOf("ma3d inspect assets/music.ogg", "ma3d inspect assets/sky.exr"),
            ),
            CommandHelp(
                name = "audit",
                summary = "deep doctor: ma3d.rot/lock, scripts, tests, assets",
                usage = "ma3d audit [project-dir]",
                options = Wave7Commands.auditSpecs,
                details =
                    listOf(
                        "Checks ma3d.lock freshness against ma3d.rot, Rotlang",
                        "script/test presence and open-format asset inventory.",
                    ),
                examples = listOf("ma3d audit", "ma3d audit my-game --json"),
            ),
            CommandHelp(
                name = "migrate-api",
                summary = "apply built-in 0.x API migrations to a Rotlang file",
                usage = "ma3d migrate-api <file.rot> [--from <v>] [--to <v>] [--write]",
                options = Wave6Commands.migrateApiSpecs,
                details =
                    listOf(
                        "Semver: 0.x may break between minors, always with a migration.",
                        "Token-aware renames; strings and comments are never rewritten.",
                        "Dry run by default; --write applies.",
                    ),
                examples = listOf("ma3d migrate-api scripts/main.rot --from 0.1.0 --write"),
            ),
            CommandHelp(
                name = "fuzz",
                summary = "deterministic importer fuzzing (PNG/KTX2/EXR/Ogg/glTF)",
                usage = "ma3d fuzz [--iterations <n>] [--seed <n>] [target]",
                options = Wave6Commands.fuzzSpecs,
                details =
                    listOf(
                        "Mutates seed inputs with a seeded RNG; clean rejections are",
                        "expected, crashes fail the command. Same seed, same run.",
                    ),
                examples = listOf("ma3d fuzz --iterations 2000", "ma3d fuzz gltf-rig"),
            ),
            CommandHelp(
                name = "completions",
                summary = "shell completions generated from this help (bash/zsh/fish/powershell/elvish)",
                usage = "ma3d completions <bash|zsh|fish|powershell|elvish>",
                options = Wave8Commands.completionsSpecs,
                details =
                    listOf(
                        "Generated from the same command table as `ma3d help`,",
                        "so completions never drift from the toolchain surface.",
                        "Install: ma3d completions bash > ~/.local/share/bash-completion/completions/ma3d",
                    ),
                examples = listOf("ma3d completions bash", "ma3d completions fish"),
            ),
            CommandHelp(
                name = "stats",
                summary = "project census: scripts, scenes, functions, assets, task markers",
                usage = "ma3d stats [project-dir]",
                options = Wave8Commands.statsSpecs,
                details =
                    listOf(
                        "Counts Rotlang lines, scenes, functions and declarations,",
                        "assets by extension and task markers. Read-only.",
                    ),
                examples = listOf("ma3d stats", "ma3d stats my-game --json"),
            ),
            CommandHelp(
                name = "graph",
                summary = "scene graph: declared scenes, navigation edges, unreachable scenes",
                usage = "ma3d graph [project-dir] [--format text|dot|mermaid]",
                options = Wave8Commands.graphSpecs,
                details =
                    listOf(
                        "Edges come from sceneGo/scenePush/sceneEnter targets.",
                        "Dangling targets (no such scene) fail the command;",
                        "--format dot emits Graphviz for Studio/CI diagrams.",
                    ),
                examples = listOf("ma3d graph", "ma3d graph --format dot"),
            ),
            CommandHelp(
                name = "verify",
                summary = "CI gate: layout, entry rule, lockfile, determinism lint, scene graph",
                usage = "ma3d verify [project-dir] [--strict]",
                options = Wave8Commands.verifySpecs,
                details =
                    listOf(
                        "One command for CI: descriptor/layout validation, the",
                        "entry rule (scene game, or fun main for tools), ma3d.lock",
                        "presence, determinism lint (wall-clock / unseeded random",
                        "in gameplay scripts) and dangling scene targets.",
                        "--strict makes warnings fail too.",
                    ),
                examples = listOf("ma3d verify", "ma3d verify my-game --strict --json"),
            ),
            CommandHelp(
                name = "export-plan",
                summary = "AOT export plan without compiling (crate, triple, library, entry)",
                usage = "ma3d export-plan [project-dir] [--target host|linux|windows|macos]",
                options = Wave8Commands.exportPlanSpecs,
                details =
                    listOf(
                        "Dry run of `ma3d export`: Rotlang -> Rust -> native",
                        "library (.so/.dll/.dylib). Asserts the plan in CI before",
                        "paying for rustc; fails when no entry is declared.",
                    ),
                examples = listOf("ma3d export-plan", "ma3d export-plan --target windows"),
            ),
            CommandHelp(
                name = "templates",
                summary = "list project templates, or show one template's files",
                usage = "ma3d templates [id]",
                options = Wave8Commands.templatesSpecs,
                details =
                    listOf(
                        "The same starters Ma3d Studio offers and",
                        "`ma3d new --template <id>` creates.",
                    ),
                examples = listOf("ma3d templates", "ma3d templates 2d"),
            ),
            CommandHelp(
                name = "lint",
                summary = "style/structure lint over Rotlang scripts (L9xx codes)",
                usage = "ma3d lint [project-dir] [--strict] [--max-line <n>]",
                options = Wave9Commands.lintSpecs,
                details =
                    listOf(
                        "Over-long lines, trailing whitespace, tabs, over-long",
                        "functions, duplicate declarations and task markers.",
                        "Duplicates are errors; the rest warn unless --strict.",
                    ),
                examples = listOf("ma3d lint", "ma3d lint my-game --strict --json"),
            ),
            CommandHelp(
                name = "deps",
                summary = "script dependency graph: who calls whose functions",
                usage = "ma3d deps [project-dir] [--format text|dot|mermaid]",
                options = Wave9Commands.depsSpecs,
                details =
                    listOf(
                        "An edge A -> B when A calls a function B declares.",
                        "Dependency cycles are reported and fail the command.",
                    ),
                examples = listOf("ma3d deps", "ma3d deps --format mermaid"),
            ),
            CommandHelp(
                name = "i18n",
                summary = "localization census: tr(en, es) pairs and coverage",
                usage = "ma3d i18n [project-dir] [--strict]",
                options = Wave9Commands.i18nSpecs,
                details =
                    listOf(
                        "Spanish is first-class: untranslated pairs and bare",
                        "drawText strings bypassing tr are counted. --strict",
                        "makes untranslated pairs fail the gate.",
                    ),
                examples = listOf("ma3d i18n", "ma3d i18n my-game --strict"),
            ),
            CommandHelp(
                name = "a11y",
                summary = "accessibility lint: text size floor, settings hooks",
                usage = "ma3d a11y [project-dir] [--strict]",
                options = Wave9Commands.a11ySpecs,
                details =
                    listOf(
                        "drawText below 12px is an error; missing reducedFlash,",
                        "textScale or highContrast hooks warn (ADR-0028).",
                    ),
                examples = listOf("ma3d a11y", "ma3d a11y my-game --strict --json"),
            ),
            CommandHelp(
                name = "add-scene",
                summary = "scaffold a new scene file (D2 white on black)",
                usage = "ma3d add-scene <sceneName> [project-dir]",
                options = Wave9Commands.addSceneSpecs,
                details =
                    listOf(
                        "Creates scripts/<sceneName>.rot with enter/tick/draw",
                        "and an ESC return edge. Refuses to overwrite or to",
                        "redeclare an existing scene.",
                    ),
                examples = listOf("ma3d add-scene credits", "ma3d add-scene pause my-game"),
            ),
            CommandHelp(
                name = "release",
                summary = "release gate: verify + lint + i18n + a11y + lockfile",
                usage = "ma3d release [project-dir] [--strict]",
                options = Wave9Commands.releaseSpecs,
                details =
                    listOf(
                        "One verdict for CI before a store build. --strict",
                        "promotes every warning (and a missing lock) to failure.",
                    ),
                examples = listOf("ma3d release", "ma3d release my-game --strict --json"),
            ),
            CommandHelp(
                name = "help",
                summary = "show this help, or help for one command",
                usage = "ma3d help [command]",
                options = emptyList(),
                details = listOf("`ma3d <command> --help` works too."),
                examples = listOf("ma3d help", "ma3d help build"),
            ),
        )

    fun commandNames(): List<String> = commands.map { it.name }

    fun overview(): List<String> {
        val width = commands.maxOf { it.name.length }
        val lines =
            mutableListOf(
                Toolchain.banner(),
                "",
                "usage: ma3d <command> [args] [--json]",
                "",
                "commands:",
            )
        for (command in commands) {
            lines += "  ${command.name.padEnd(width)}  ${command.summary}"
        }
        lines +=
            listOf(
                "",
                "global options:",
                "  --json        machine-readable JSON output (one line)",
                "  --help, -h    help for a command: ma3d <command> --help",
                "  --version, -V toolchain version",
                "",
                "exit codes: 0 ok, 1 problem found, 2 usage error",
                "Ma3d Studio drives these same commands; anything Studio can do,",
                "CI can do headlessly with the toolchain.",
            )
        return lines
    }

    fun forCommand(name: String): List<String>? {
        val command = commands.firstOrNull { it.name == name } ?: return null
        val lines =
            mutableListOf(
                "ma3d ${command.name} — ${command.summary}",
                "",
                "usage: ${command.usage}",
            )
        if (command.options.isNotEmpty()) {
            lines += ""
            lines += "options:"
            lines += Options.helpLines(command.options)
            lines += "  --json        machine-readable JSON output"
        }
        if (command.details.isNotEmpty()) {
            lines += ""
            lines += command.details
        }
        if (command.examples.isNotEmpty()) {
            lines += ""
            lines += "examples:"
            lines += command.examples.map { "  $it" }
        }
        return lines
    }

    fun overviewJson(): JsonValue =
        jsonObj(
            "command" to JsonValue.Str("help"),
            "ok" to JsonValue.Bool(true),
            "toolchain" to Toolchain.versionJson(),
            "commands" to
                JsonValue.Arr(
                    commands.map { command ->
                        jsonObj(
                            "name" to JsonValue.Str(command.name),
                            "summary" to JsonValue.Str(command.summary),
                            "usage" to JsonValue.Str(command.usage),
                        )
                    },
                ),
            "exitCodes" to
                jsonObj(
                    "ok" to JsonValue.Num(ExitCodes.OK.toLong()),
                    "failure" to JsonValue.Num(ExitCodes.FAILURE.toLong()),
                    "usage" to JsonValue.Num(ExitCodes.USAGE.toLong()),
                ),
        )

    /** Closest known command for a typo, or null when nothing is close. */
    fun suggest(input: String): String? {
        val candidates = commandNames() + listOf("fmt", "test", "docs", "examples", "repl")
        return candidates
            .map { it to editDistance(input.lowercase(), it) }
            .filter { (_, distance) -> distance <= 2 }
            .minByOrNull { it.second }
            ?.first
    }

    private fun editDistance(
        a: String,
        b: String,
    ): Int {
        var previous = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val current = IntArray(b.length + 1)
            current[0] = i
            for (j in 1..b.length) {
                val substitution = previous[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1
                current[j] = minOf(previous[j] + 1, current[j - 1] + 1, substitution)
            }
            previous = current
        }
        return previous[b.length]
    }
}
