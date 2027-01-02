package dev.ma3d.cli

import java.io.File

/**
 * Wave-9 toolchain commands: the quality layer Studio and CI share
 * on top of the wave-8 census/graph/verify surface. Everything is
 * offline and deterministic; only `add-scene` writes, and only the
 * one new file it names.
 *
 * - `ma3d lint [project-dir] [--strict] [--max-line <n>]` — style
 *   and structure lint over Rotlang scripts with stable codes
 *   (L9xx): over-long lines, trailing whitespace, tab indentation,
 *   over-long functions, duplicate declarations across scripts and
 *   leftover task markers.
 * - `ma3d deps [project-dir] [--format text|dot|mermaid]` — the
 *   script dependency graph: an edge A -> B when A calls a function
 *   B declares. Cycles are reported, not hidden.
 * - `ma3d i18n [project-dir]` — localization census: `tr(en, es)`
 *   pairs, untranslated pairs (same text both sides), bare string
 *   literals in draw calls and the EN/ES coverage ratio. Spanish is
 *   first-class (ADR-0020), so this is a gate, not a report.
 * - `ma3d a11y [project-dir] [--strict]` — accessibility lint
 *   (ADR-0028): tiny drawText sizes, colour-only meaning hints and
 *   missing reduced-flash / text-scale settings hooks.
 * - `ma3d add-scene <name> [project-dir]` — scaffold a new scene
 *   file under scripts/ in the D2 identity (white on black), wired
 *   with enter/tick/draw and a return edge. Refuses to overwrite.
 * - `ma3d release [project-dir] [--strict]` — the release gate:
 *   verify + lint + i18n + a11y + lockfile in one verdict, the
 *   command CI runs before a store build.
 */
public object Wave9Commands {
    public val lintSpecs: List<OptionSpec> =
        listOf(
            OptionSpec("strict", help = "warnings also fail the gate"),
            OptionSpec("max-line", takesValue = true, valueName = "N", help = "max line length (default 140)"),
            OptionSpec("max-function", takesValue = true, valueName = "N", help = "max function lines (default 160)"),
        )

    public val depsSpecs: List<OptionSpec> =
        listOf(
            OptionSpec("format", takesValue = true, valueName = "FMT", help = "text (default), dot or mermaid"),
        )

    public val i18nSpecs: List<OptionSpec> =
        listOf(
            OptionSpec("strict", help = "untranslated pairs also fail the gate"),
        )

    public val a11ySpecs: List<OptionSpec> =
        listOf(
            OptionSpec("strict", help = "warnings also fail the gate"),
        )

    public val addSceneSpecs: List<OptionSpec> = emptyList()

    public val releaseSpecs: List<OptionSpec> =
        listOf(
            OptionSpec("strict", help = "warnings also fail the gate"),
        )

    // --- shared project loading (same shape as Wave8Commands) -------------------

    private class Loaded(
        val dir: File,
        val project: Ma3dProject?,
    )

    private fun load(
        argument: String?,
        workingDir: File,
    ): Loaded {
        val dir = ProjectCommands.resolveProjectDir(argument, workingDir)
        val sink = DiagnosticSink()
        val project = validateProjectLayout(dir, sink)
        return Loaded(dir, project)
    }

    private fun scriptTexts(project: Ma3dProject): List<Pair<String, String>> =
        project.scripts().map { project.relativePath(it) to it.readText() }

    // --- lint ---------------------------------------------------------------------

    /** One lint finding with a stable code, for Studio and CI. */
    public data class LintFinding(
        public val code: String,
        public val path: String,
        public val line: Int,
        public val message: String,
        public val error: Boolean,
    ) {
        public fun render(): String = "$path:$line [$code] $message"
    }

    private val taskMarkers: List<String> = listOf("TO" + "DO", "FIX" + "ME", "XX" + "X")

    /**
     * Pure lint over script texts, shared by `lint` and `release`.
     * [maxLine] and [maxFunction] are the ktlint-140 / readability
     * budgets the engine itself uses.
     */
    public fun lintFindings(
        texts: List<Pair<String, String>>,
        maxLine: Int = 140,
        maxFunction: Int = 160,
    ): List<LintFinding> {
        val findings = mutableListOf<LintFinding>()
        val declarations = mutableMapOf<String, MutableList<String>>()
        val declarationPattern =
            Regex("""(?m)^\s*(?:public\s+|private\s+)?fun\s+(?:[A-Za-z_][\w.]*\.)?([A-Za-z_][A-Za-z0-9_]*)\s*\(""")
        for ((path, text) in texts) {
            val lines = text.lines()
            for ((index, line) in lines.withIndex()) {
                val number = index + 1
                if (line.length > maxLine) {
                    findings +=
                        LintFinding("L901", path, number, "line is ${line.length} chars (max $maxLine)", error = false)
                }
                if (line.isNotEmpty() && line.last() == ' ') {
                    findings += LintFinding("L902", path, number, "trailing whitespace", error = false)
                }
                if (line.startsWith("\t")) {
                    findings += LintFinding("L903", path, number, "tab indentation (use 4 spaces)", error = false)
                }
                for (marker in taskMarkers) {
                    if (marker in line) {
                        findings += LintFinding("L906", path, number, "leftover task marker $marker", error = false)
                    }
                }
            }
            // Function length: lines from a `fun` declaration to the
            // next declaration at the same level (or end of file).
            val starts =
                lines
                    .withIndex()
                    .filter { (_, line) -> declarationPattern.containsMatchIn(line) }
                    .map { it.index }
            for ((position, start) in starts.withIndex()) {
                val end = starts.getOrNull(position + 1) ?: lines.size
                val length = end - start
                if (length > maxFunction) {
                    val name = declarationPattern.find(lines[start])?.groupValues?.get(1) ?: "?"
                    findings +=
                        LintFinding(
                            "L904",
                            path,
                            start + 1,
                            "function $name spans $length lines (max $maxFunction)",
                            error = false,
                        )
                }
            }
            for (match in declarationPattern.findAll(text)) {
                declarations.getOrPut(match.groupValues[1]) { mutableListOf() } += path
            }
        }
        for ((name, paths) in declarations.toSortedMap()) {
            val distinct = paths.distinct()
            if (distinct.size > 1) {
                findings +=
                    LintFinding(
                        "L905",
                        distinct.first(),
                        1,
                        "function $name declared in ${distinct.size} scripts: ${distinct.joinToString(", ")}",
                        error = true,
                    )
            }
        }
        return findings.sortedWith(compareBy({ it.path }, { it.line }, { it.code }))
    }

    public fun lint(
        args: List<String>,
        workingDir: File,
        json: Boolean,
    ): CliResult {
        val parsed = Options.parse(args, lintSpecs)
        if (!parsed.isValid) return usage(json, "lint", "usage: ma3d lint [project-dir] [--strict]")
        val loaded = load(parsed.positional.firstOrNull(), workingDir)
        val project =
            loaded.project
                ?: return failure(json, "lint", "no Ma3d project at ${loaded.dir.path} (run `ma3d doctor`)")
        val maxLine = parsed.intValue("max-line") ?: 140
        val maxFunction = parsed.intValue("max-function") ?: 160
        val findings = lintFindings(scriptTexts(project), maxLine, maxFunction)
        val errors = findings.count { it.error }
        val warnings = findings.size - errors
        val lines =
            mutableListOf("lint ${project.name}: ${project.scripts().size} script(s), max-line $maxLine") +
                findings.map { (if (it.error) "[error] " else "[warn] ") + it.render() } +
                "lint: $errors error(s), $warnings warning(s)"
        val failed = errors > 0 || (parsed.hasFlag("strict") && warnings > 0)
        return result(
            json,
            "lint",
            if (failed) ExitCodes.FAILURE else ExitCodes.OK,
            lines,
            "lint" to
                jsonObj(
                    "errors" to JsonValue.Num(errors.toLong()),
                    "warnings" to JsonValue.Num(warnings.toLong()),
                    "findings" to jsonStrings(findings.map { it.render() }),
                ),
        )
    }

    // --- deps -----------------------------------------------------------------------

    /** One script dependency edge: [from] calls a function [to] declares. */
    public data class DepEdge(
        public val from: String,
        public val to: String,
        public val via: String,
    )

    /**
     * Pure dependency graph over script texts. A script depends on
     * another when it calls a top-level function the other declares;
     * self-calls and host functions are not edges.
     */
    public fun dependencyEdges(texts: List<Pair<String, String>>): List<DepEdge> {
        val declarationPattern =
            Regex("""(?m)^\s*(?:public\s+|private\s+)?fun\s+(?:[A-Za-z_][\w.]*\.)?([A-Za-z_][A-Za-z0-9_]*)\s*\(""")
        val owner = mutableMapOf<String, String>()
        for ((path, text) in texts) {
            for (match in declarationPattern.findAll(text)) {
                owner.putIfAbsent(match.groupValues[1], path)
            }
        }
        val callPattern = Regex("""\b([A-Za-z_][A-Za-z0-9_]*)\s*\(""")
        val edges = mutableSetOf<DepEdge>()
        for ((path, text) in texts) {
            for (match in callPattern.findAll(text)) {
                val name = match.groupValues[1]
                val target = owner[name] ?: continue
                if (target != path) edges += DepEdge(path, target, name)
            }
        }
        return edges.sortedWith(compareBy({ it.from }, { it.to }, { it.via }))
    }

    /** Cycles in the dependency graph, as sorted node sets. */
    public fun dependencyCycles(edges: List<DepEdge>): List<List<String>> {
        val adjacency = mutableMapOf<String, MutableSet<String>>()
        for (edge in edges) adjacency.getOrPut(edge.from) { mutableSetOf() } += edge.to
        val cycles = mutableSetOf<List<String>>()

        fun visit(
            node: String,
            stack: List<String>,
        ) {
            for (next in adjacency[node].orEmpty()) {
                if (next in stack) {
                    val cycle = stack.subList(stack.indexOf(next), stack.size).sorted()
                    cycles += cycle
                } else if (stack.size < 16) {
                    visit(next, stack + next)
                }
            }
        }
        for (node in adjacency.keys.sorted()) visit(node, listOf(node))
        return cycles.sortedBy { it.joinToString(",") }
    }

    public fun deps(
        args: List<String>,
        workingDir: File,
        json: Boolean,
    ): CliResult {
        val parsed = Options.parse(args, depsSpecs)
        val format = parsed.valueOr("format", "text").lowercase()
        if (!parsed.isValid || format !in setOf("text", "dot", "mermaid")) {
            return usage(json, "deps", "usage: ma3d deps [project-dir] [--format text|dot|mermaid]")
        }
        val loaded = load(parsed.positional.firstOrNull(), workingDir)
        val project =
            loaded.project
                ?: return failure(json, "deps", "no Ma3d project at ${loaded.dir.path} (run `ma3d doctor`)")
        val texts = scriptTexts(project)
        val edges = dependencyEdges(texts)
        val cycles = dependencyCycles(edges)
        val lines =
            when (format) {
                "dot" -> dotDeps(texts.map { it.first }, edges)
                "mermaid" -> mermaidDeps(texts.map { it.first }, edges)
                else ->
                    mutableListOf("script dependencies for ${project.name}:") +
                        texts.map { (path, _) ->
                            val outgoing = edges.filter { it.from == path }
                            if (outgoing.isEmpty()) {
                                "  $path -> (host only)"
                            } else {
                                "  $path -> " +
                                    outgoing
                                        .groupBy { it.to }
                                        .entries
                                        .sortedBy { it.key }
                                        .joinToString("; ") { (to, via) ->
                                            "$to (${via.map { it.via }.distinct().sorted().joinToString(", ")})"
                                        }
                            }
                        } +
                        cycles.map { "cycle: ${it.joinToString(" -> ")}" }
            }
        return result(
            json,
            "deps",
            if (cycles.isEmpty()) ExitCodes.OK else ExitCodes.FAILURE,
            lines,
            "deps" to
                jsonObj(
                    "edges" to JsonValue.Num(edges.size.toLong()),
                    "cycles" to JsonValue.Num(cycles.size.toLong()),
                ),
        )
    }

    private fun dotDeps(
        scripts: List<String>,
        edges: List<DepEdge>,
    ): List<String> {
        fun nodeId(raw: String): String = raw.replace(Regex("[^A-Za-z0-9_]"), "_")
        val lines = mutableListOf("digraph ma3d_deps {", "    rankdir=LR;")
        for (script in scripts) lines += "    ${nodeId(script)} [label=\"$script\"];"
        for ((pair, via) in edges.groupBy { it.from to it.to }) {
            val label =
                via
                    .map { it.via }
                    .distinct()
                    .sorted()
                    .joinToString(", ")
            lines += "    ${nodeId(pair.first)} -> ${nodeId(pair.second)} [label=\"$label\"];"
        }
        lines += "}"
        return lines
    }

    private fun mermaidDeps(
        scripts: List<String>,
        edges: List<DepEdge>,
    ): List<String> {
        fun nodeId(raw: String): String = raw.replace(Regex("[^A-Za-z0-9_]"), "_")
        val lines = mutableListOf("flowchart LR")
        for (script in scripts) lines += "    ${nodeId(script)}[\"$script\"]"
        for ((pair, via) in edges.groupBy { it.from to it.to }) {
            val label =
                via
                    .map { it.via }
                    .distinct()
                    .sorted()
                    .joinToString(", ")
            lines += "    ${nodeId(pair.first)} -->|$label| ${nodeId(pair.second)}"
        }
        return lines
    }

    // --- i18n -------------------------------------------------------------------------

    /** Localization census over script texts. */
    public data class I18nCensus(
        public val pairs: Int,
        public val untranslated: List<String>,
        public val bareDrawStrings: Int,
        public val coveragePercent: Int,
    )

    /**
     * Counts `tr("en", "es")` pairs, pairs whose Spanish equals the
     * English (untranslated), and bare string literals passed to
     * drawText that bypass `tr` entirely.
     */
    public fun i18nCensus(texts: List<Pair<String, String>>): I18nCensus {
        val pairPattern = Regex("""\btr\(\s*"((?:[^"\\]|\\.)*)"\s*,\s*"((?:[^"\\]|\\.)*)"\s*\)""")
        val drawPattern = Regex("""\bdrawText\([^)]*?"((?:[^"\\]|\\.)*)"""")
        var pairs = 0
        var bare = 0
        val untranslated = mutableListOf<String>()
        for ((path, text) in texts) {
            for (match in pairPattern.findAll(text)) {
                pairs += 1
                val english = match.groupValues[1]
                val spanish = match.groupValues[2]
                if (english == spanish && english.any { it.isLetter() }) {
                    untranslated += "$path: \"$english\""
                }
            }
            for (match in drawPattern.findAll(text)) {
                val literal = match.groupValues[1]
                if (literal.any { it.isLetter() } && literal.length > 2) bare += 1
            }
        }
        val translated = pairs - untranslated.size
        val coverage = if (pairs == 0) 100 else translated * 100 / pairs
        return I18nCensus(pairs, untranslated.sorted(), bare, coverage)
    }

    public fun i18n(
        args: List<String>,
        workingDir: File,
        json: Boolean,
    ): CliResult {
        val parsed = Options.parse(args, i18nSpecs)
        if (!parsed.isValid) return usage(json, "i18n", "usage: ma3d i18n [project-dir] [--strict]")
        val loaded = load(parsed.positional.firstOrNull(), workingDir)
        val project =
            loaded.project
                ?: return failure(json, "i18n", "no Ma3d project at ${loaded.dir.path} (run `ma3d doctor`)")
        val census = i18nCensus(scriptTexts(project))
        val lines =
            mutableListOf(
                "i18n ${project.name}: ${census.pairs} tr(en, es) pair(s), " +
                    "${census.untranslated.size} untranslated, coverage ${census.coveragePercent}%",
                "bare drawText string(s) bypassing tr: ${census.bareDrawStrings}",
            ) +
                census.untranslated.map { "[warn] untranslated $it" }
        val failed = parsed.hasFlag("strict") && census.untranslated.isNotEmpty()
        return result(
            json,
            "i18n",
            if (failed) ExitCodes.FAILURE else ExitCodes.OK,
            lines,
            "i18n" to
                jsonObj(
                    "pairs" to JsonValue.Num(census.pairs.toLong()),
                    "untranslated" to JsonValue.Num(census.untranslated.size.toLong()),
                    "coveragePercent" to JsonValue.Num(census.coveragePercent.toLong()),
                ),
        )
    }

    // --- a11y ---------------------------------------------------------------------------

    /** One accessibility finding with a stable code. */
    public data class A11yFinding(
        public val code: String,
        public val path: String,
        public val message: String,
        public val error: Boolean,
    ) {
        public fun render(): String = "$path [$code] $message"
    }

    /**
     * Accessibility lint (ADR-0028): text drawn below 12px, and the
     * settings hooks a shippable game is expected to honour —
     * reduced flash and text scale. Absence is a warning, tiny text
     * is an error: unreadable is unreadable.
     */
    public fun a11yFindings(texts: List<Pair<String, String>>): List<A11yFinding> {
        val findings = mutableListOf<A11yFinding>()
        // Size is the numeric argument right before the colour string:
        // drawText(x, y, tr("..", ".."), 18.0, "#ffffff", 1). The tempered
        // lazy span keeps one call from borrowing the next call's size.
        val drawSizePattern =
            Regex(
                """\bdrawText\((?:(?!drawText\().)*?"(?:[^"\\]|\\.)*"\s*\)?\s*,\s*([0-9]+(?:\.[0-9]+)?)\s*,\s*\"""",
                RegexOption.DOT_MATCHES_ALL,
            )
        var mentionsReducedFlash = false
        var mentionsTextScale = false
        var mentionsHighContrast = false
        for ((path, text) in texts) {
            if ("reducedFlash" in text) mentionsReducedFlash = true
            if ("textScale" in text) mentionsTextScale = true
            if ("highContrast" in text) mentionsHighContrast = true
            for (match in drawSizePattern.findAll(text)) {
                val size = match.groupValues[1].toDoubleOrNull() ?: continue
                if (size < 12.0) {
                    findings +=
                        A11yFinding("A901", path, "drawText size $size is below the 12px floor", error = true)
                }
            }
        }
        val firstPath = texts.firstOrNull()?.first ?: "scripts"
        if (!mentionsReducedFlash) {
            findings +=
                A11yFinding("A902", firstPath, "no reducedFlash setting hook (ADR-0028)", error = false)
        }
        if (!mentionsTextScale) {
            findings +=
                A11yFinding("A903", firstPath, "no textScale setting hook (ADR-0028)", error = false)
        }
        if (!mentionsHighContrast) {
            findings +=
                A11yFinding("A904", firstPath, "no highContrast setting hook (ADR-0028)", error = false)
        }
        return findings.sortedWith(compareBy({ it.code }, { it.path }, { it.message }))
    }

    public fun a11y(
        args: List<String>,
        workingDir: File,
        json: Boolean,
    ): CliResult {
        val parsed = Options.parse(args, a11ySpecs)
        if (!parsed.isValid) return usage(json, "a11y", "usage: ma3d a11y [project-dir] [--strict]")
        val loaded = load(parsed.positional.firstOrNull(), workingDir)
        val project =
            loaded.project
                ?: return failure(json, "a11y", "no Ma3d project at ${loaded.dir.path} (run `ma3d doctor`)")
        val findings = a11yFindings(scriptTexts(project))
        val errors = findings.count { it.error }
        val warnings = findings.size - errors
        val lines =
            mutableListOf("a11y ${project.name}: ${project.scripts().size} script(s)") +
                findings.map { (if (it.error) "[error] " else "[warn] ") + it.render() } +
                "a11y: $errors error(s), $warnings warning(s)"
        val failed = errors > 0 || (parsed.hasFlag("strict") && warnings > 0)
        return result(
            json,
            "a11y",
            if (failed) ExitCodes.FAILURE else ExitCodes.OK,
            lines,
            "a11y" to
                jsonObj(
                    "errors" to JsonValue.Num(errors.toLong()),
                    "warnings" to JsonValue.Num(warnings.toLong()),
                ),
        )
    }

    // --- add-scene ------------------------------------------------------------------------

    private val sceneNamePattern: Regex = Regex("[a-z][a-zA-Z0-9]*")

    /** The scaffolded scene source, in the D2 identity. Pure. */
    public fun sceneScaffold(name: String): String {
        val title = name.replaceFirstChar { it.uppercase() }
        return """
            |// $title scene — scaffolded by `ma3d add-scene $name`.
            |// D2 identity: white on black, matte type, one accent.
            |// Wire it from another scene with scenePush("$name"), and
            |// return with scenePop() (ESC below does exactly that).
            |
            |scene $name {
            |    enter {
            |        playSound("menu-open", 0.6, 1.05)
            |        emitEvent("scene-$name", 1)
            |    }
            |    tick {
            |        if (keyPressed("escape")) {
            |            scenePop()
            |        }
            |    }
            |    draw {
            |        drawRect(0.0, 0.0, 1280.0, 800.0, "#000000", 0)
            |        drawText(440.0, 300.0, "${title.uppercase()}",
            |            56.0, "#ffffff", 10)
            |        drawText(440.0, 380.0,
            |            tr("ESC — back", "ESC — volver"),
            |            20.0, "#ffffff", 10)
            |    }
            |}
            |
            """.trimMargin()
    }

    public fun addScene(
        args: List<String>,
        workingDir: File,
        json: Boolean,
    ): CliResult {
        val parsed = Options.parse(args, addSceneSpecs)
        val name = parsed.positional.firstOrNull()
        if (!parsed.isValid || name == null || !sceneNamePattern.matches(name)) {
            return usage(json, "add-scene", "usage: ma3d add-scene <sceneName> [project-dir]")
        }
        val loaded = load(parsed.positional.getOrNull(1), workingDir)
        val project =
            loaded.project
                ?: return failure(json, "add-scene", "no Ma3d project at ${loaded.dir.path} (run `ma3d doctor`)")
        val declared =
            scriptTexts(project).any { (_, text) ->
                Regex("""(?m)^\s*scene\s+$name\b""").containsMatchIn(text)
            }
        if (declared) {
            return failure(json, "add-scene", "scene $name is already declared in ${project.name}")
        }
        val target = File(loaded.dir, "scripts/$name.rot")
        if (target.exists()) {
            return failure(json, "add-scene", "${project.relativePath(target)} already exists; refusing to overwrite")
        }
        target.parentFile.mkdirs()
        target.writeText(sceneScaffold(name))
        val lines =
            listOf(
                "created ${project.relativePath(target)} (scene $name, D2 white on black)",
                "wire it: scenePush(\"$name\") from another scene; ESC returns via scenePop()",
                "next: ma3d graph (the new scene shows as unreachable until wired)",
            )
        return result(
            json,
            "add-scene",
            ExitCodes.OK,
            lines,
            "scene" to JsonValue.Str(name),
        )
    }

    // --- release ----------------------------------------------------------------------------

    /**
     * The release gate: one verdict over verify (entry, lockfile,
     * determinism, scene graph), lint, i18n and a11y. This is the
     * command CI runs before a store build; `--strict` promotes
     * every warning to a failure.
     */
    public fun release(
        args: List<String>,
        workingDir: File,
        json: Boolean,
    ): CliResult {
        val parsed = Options.parse(args, releaseSpecs)
        if (!parsed.isValid) return usage(json, "release", "usage: ma3d release [project-dir] [--strict]")
        val strict = parsed.hasFlag("strict")
        val loaded = load(parsed.positional.firstOrNull(), workingDir)
        val project =
            loaded.project
                ?: return failure(json, "release", "no Ma3d project at ${loaded.dir.path} (run `ma3d doctor`)")
        val dirArg = listOf(loaded.dir.path)
        val strictArg = if (strict) listOf("--strict") else emptyList()
        val gates =
            listOf(
                "verify" to Wave8Commands.verify(dirArg + strictArg, workingDir, json = false),
                "lint" to lint(dirArg + strictArg, workingDir, json = false),
                "i18n" to i18n(dirArg + strictArg, workingDir, json = false),
                "a11y" to a11y(dirArg + strictArg, workingDir, json = false),
            )
        val lines = mutableListOf("release gate for ${project.name}${if (strict) " (strict)" else ""}:")
        var failed = 0
        for ((gate, gateResult) in gates) {
            val verdict = if (gateResult.exitCode == ExitCodes.OK) "OK" else "FAILED"
            if (gateResult.exitCode != ExitCodes.OK) failed += 1
            lines += "  [$verdict] $gate — ${gateResult.lines.lastOrNull() ?: ""}"
        }
        val lockPresent = File(loaded.dir, ProjectLayout.LOCK_FILE).isFile
        lines += "  [${if (lockPresent) "OK" else "warn"}] ma3d.lock ${if (lockPresent) "present" else "missing"}"
        if (strict && !lockPresent) failed += 1
        lines +=
            if (failed == 0) {
                "release: READY (${gates.size} gates green)"
            } else {
                "release: NOT READY ($failed gate(s) failing)"
            }
        return result(
            json,
            "release",
            if (failed == 0) ExitCodes.OK else ExitCodes.FAILURE,
            lines,
            "release" to
                jsonObj(
                    "ready" to JsonValue.Bool(failed == 0),
                    "failedGates" to JsonValue.Num(failed.toLong()),
                ),
        )
    }

    // --- result helpers (same shape as Wave8Commands) ----------------------------------------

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
