package dev.ma3d.cli

import dev.ma3d.assets.AssetPackage
import dev.ma3d.assets.ContentHash
import dev.ma3d.assets.PackageBuilder
import dev.ma3d.assets.PackageCompression
import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.stdlib.RotTesting
import dev.ma3d.rotlang.stdlib.RotlangStdlib
import dev.ma3d.rotlang.vm.CompileOptions
import dev.ma3d.rotlang.vm.CompileResult
import dev.ma3d.rotlang.vm.FileModuleSource
import dev.ma3d.rotlang.vm.LoadResult
import dev.ma3d.rotlang.vm.PackageManifest
import dev.ma3d.rotlang.vm.Rotlang
import dev.ma3d.rotlang.vm.ScriptModule
import dev.ma3d.rotlang.vm.VmResult
import java.io.File

/**
 * Project commands of the Ma3d Toolchain — the operations Ma3d Studio
 * exposes in its UI and that CI runs headlessly:
 *
 * - `new` scaffolds a project from a template,
 * - `check` validates layout, descriptor, package manifest and compiles
 *   every Rotlang script,
 * - `cook` writes the deterministic cooked manifest and asset package,
 * - `build` is check + cook + a distributable `.ma3dpak` and report,
 * - `run` executes the entry script (optionally stepping `update(dt)`
 *   for a fixed number of deterministic frames),
 * - `clean` removes cooked/build outputs, `info` describes a project.
 *
 * Every command accepts `--json` for machine-readable output and uses
 * the stable exit codes in [ExitCodes]. Human output keeps the lines
 * earlier toolchain versions printed, so existing scripts keep working.
 */
internal object ProjectCommands {
    val newSpecs: List<OptionSpec> =
        listOf(
            OptionSpec(
                "template",
                takesValue = true,
                shortName = 't',
                valueName = "ID",
                help = "template: ${ProjectTemplate.ids().joinToString("|")} (default empty)",
            ),
            OptionSpec("force", shortName = 'f', help = "allow creating into an existing empty directory"),
        )
    val checkSpecs: List<OptionSpec> =
        listOf(OptionSpec("strict", help = "treat warnings as errors"))
    val cookSpecs: List<OptionSpec> =
        listOf(OptionSpec("clean", help = "delete cooked/ before cooking"))
    val buildSpecs: List<OptionSpec> =
        listOf(
            OptionSpec(
                "output",
                takesValue = true,
                shortName = 'o',
                valueName = "DIR",
                help = "output directory (default <project>/build)",
            ),
            OptionSpec("strict", help = "treat warnings as errors"),
        )
    val runSpecs: List<OptionSpec> =
        listOf(
            OptionSpec(
                "frames",
                takesValue = true,
                valueName = "N",
                help = "step update(dt) N fixed frames after main()",
            ),
            OptionSpec(
                "dt",
                takesValue = true,
                valueName = "SECONDS",
                help = "fixed timestep for --frames (default 1/60)",
            ),
        )
    val cleanSpecs: List<OptionSpec> = emptyList()
    val infoSpecs: List<OptionSpec> = emptyList()

    private fun usageError(
        command: String,
        errors: List<String>,
        json: Boolean,
    ): CliResult =
        if (json) {
            CliResult(
                ExitCodes.USAGE,
                listOf(
                    jsonObj(
                        "command" to JsonValue.Str(command),
                        "ok" to JsonValue.Bool(false),
                        "errors" to jsonStrings(errors),
                    ).render(),
                ),
            )
        } else {
            CliResult(ExitCodes.USAGE, errors + "run `ma3d help $command` for usage")
        }

    private fun registry(): HostRegistry = HostRegistry().also { RotlangStdlib.registerAll(it) }

    // -- new ---------------------------------------------------------------

    fun newProject(
        args: List<String>,
        workingDir: File,
        json: Boolean,
    ): CliResult {
        val options = Options.parse(args, newSpecs)
        if (!options.isValid) return usageError("new", options.errors, json)
        val name =
            options.positional.firstOrNull()
                ?: return usageError("new", listOf("new needs a project name"), json)
        if (options.positional.size > 1) {
            return usageError("new", listOf("new takes exactly one project name"), json)
        }
        if (!name.matches(ProjectLayout.PROJECT_NAME_PATTERN)) {
            return usageError(
                "new",
                listOf("invalid project name '$name' (letters, digits, '-' and '_', starting alphanumeric)"),
                json,
            )
        }
        val templateId = options.valueOr("template", ProjectTemplate.EMPTY.id)
        val template =
            ProjectTemplate.byId(templateId)
                ?: return usageError(
                    "new",
                    listOf(
                        "unknown template '$templateId' " +
                            "(available: ${ProjectTemplate.ids().joinToString(", ")})",
                    ),
                    json,
                )
        val dir = ProjectLayout.resolve(workingDir, name)
        if (dir.exists() && !(options.hasFlag("force") && dir.isDirectory && dir.list().isNullOrEmpty())) {
            val message = "already exists: ${dir.path}"
            return if (json) {
                CliResult(
                    ExitCodes.FAILURE,
                    listOf(
                        jsonObj(
                            "command" to JsonValue.Str("new"),
                            "ok" to JsonValue.Bool(false),
                            "errors" to jsonStrings(listOf(message)),
                        ).render(),
                    ),
                )
            } else {
                CliResult(ExitCodes.FAILURE, listOf(message))
            }
        }
        val files = template.files(name)
        for ((relative, content) in files) {
            val file = File(dir, relative)
            file.parentFile?.mkdirs()
            file.writeText(content)
        }
        File(dir, ProjectLayout.ASSETS_DIR).mkdirs()
        File(dir, ProjectLayout.SCRIPTS_DIR).mkdirs()
        File(dir, ProjectLayout.TESTS_DIR).mkdirs()
        return if (json) {
            CliResult(
                ExitCodes.OK,
                listOf(
                    jsonObj(
                        "command" to JsonValue.Str("new"),
                        "ok" to JsonValue.Bool(true),
                        "name" to JsonValue.Str(name),
                        "template" to JsonValue.Str(template.id),
                        "path" to JsonValue.Str(dir.path),
                        "files" to jsonStrings(files.keys.sorted()),
                    ).render(),
                ),
            )
        } else {
            CliResult(
                ExitCodes.OK,
                listOf(
                    "created project $name at ${dir.path}",
                    "template: ${template.id} — ${template.description}",
                    "next: ma3d check $name && ma3d run $name",
                ),
            )
        }
    }

    // -- check -------------------------------------------------------------

    /** Full validation: layout, descriptor, rot.toml and script compile. */
    fun validate(dir: File): Pair<Ma3dProject?, Diagnostics> {
        val sink = DiagnosticSink()
        val project = validateProjectLayout(dir, sink)
        val packageFile = File(dir, ProjectLayout.PACKAGE_FILE)
        if (packageFile.isFile) {
            val (manifest, errors) = PackageManifest.parse(packageFile.readText())
            if (manifest == null) {
                errors.forEach { sink.error("E401", it, ProjectLayout.PACKAGE_FILE) }
            } else if (project?.descriptor?.name != null &&
                manifest.name != project.descriptor.name
            ) {
                sink.warning(
                    "W401",
                    "rot.toml package name '${manifest.name}' differs from " +
                        "project name '${project.descriptor.name}'",
                    ProjectLayout.PACKAGE_FILE,
                )
            }
        }
        if (project != null &&
            project.projectFile == null &&
            !File(dir, ProjectLayout.PROJECT_FILE).isFile
        ) {
            sink.warning(
                "W523",
                "no ma3d.rot project file; run `ma3d migrate` to generate one (ADR-0011)",
                ProjectLayout.PROJECT_FILE,
            )
        }
        if (project?.projectFile != null) {
            val lockFile = File(dir, ProjectLayout.LOCK_FILE)
            val hash = ContentHash.of(File(dir, ProjectLayout.PROJECT_FILE).readBytes()).hex
            if (!lockFile.isFile) {
                if (project.projectFile.dependencies.isNotEmpty()) {
                    sink.warning(
                        "W524",
                        "ma3d.lock missing; run `ma3d lock` to pin dependencies",
                        ProjectLayout.LOCK_FILE,
                    )
                }
            } else if (Ma3dLockfile.recordedHash(lockFile.readText()) != hash) {
                sink.warning(
                    "W525",
                    "ma3d.lock is stale (ma3d.rot changed); run `ma3d lock`",
                    ProjectLayout.LOCK_FILE,
                )
            }
        }
        if (project != null) {
            val scriptsDir = File(dir, ProjectLayout.SCRIPTS_DIR)
            val host = registry()
            // Test scripts additionally get the assert* host functions,
            // exactly as `ma3d rot test` registers them.
            val testHost = RotTesting.assertionRegistry(mutableListOf())
            val testScripts = project.tests().toSet()
            for (script in project.scripts() + project.tests()) {
                val result =
                    Rotlang.compile(
                        script.readText(),
                        if (script in testScripts) testHost else host,
                        CompileOptions(moduleSource = FileModuleSource(scriptsDir.toPath())),
                    )
                when (result) {
                    is CompileResult.Failed ->
                        result.errors.forEach { error ->
                            sink.error("E301", error.toString(), project.relativePath(script))
                        }
                    is CompileResult.Ok ->
                        result.warnings.forEach { warning ->
                            sink.warning("W301", warning.toString(), project.relativePath(script))
                        }
                }
            }
        }
        return project to sink.build()
    }

    fun checkProject(
        args: List<String>,
        workingDir: File,
        json: Boolean,
    ): CliResult {
        val options = Options.parse(args, checkSpecs)
        if (!options.isValid) return usageError("check", options.errors, json)
        val dir = resolveProjectDir(options.positional.firstOrNull(), workingDir)
        val (project, diagnostics) = validate(dir)
        val failed =
            diagnostics.hasErrors ||
                (options.hasFlag("strict") && diagnostics.warnings.isNotEmpty())
        if (json) {
            return CliResult(
                if (failed) ExitCodes.FAILURE else ExitCodes.OK,
                listOf(
                    jsonObj(
                        "command" to JsonValue.Str("check"),
                        "ok" to JsonValue.Bool(!failed),
                        "project" to (project?.toJson() ?: JsonValue.Null),
                        "path" to JsonValue.Str(dir.path),
                        "diagnostics" to diagnostics.toJson(),
                    ).render(),
                ),
            )
        }
        val lines =
            diagnostics.items.map { diagnostic ->
                if (diagnostic.severity == Severity.ERROR) {
                    val where = diagnostic.path?.let { "$it: " } ?: ""
                    "problem: $where${diagnostic.message}"
                } else {
                    diagnostic.render()
                }
            }
        return if (failed) {
            CliResult(ExitCodes.FAILURE, lines + "check failed: ${diagnostics.summary()}")
        } else {
            CliResult(ExitCodes.OK, lines + "project ok: ${dir.path}")
        }
    }

    // -- cook --------------------------------------------------------------

    private data class CookOutcome(
        val project: Ma3dProject,
        val diagnostics: Diagnostics,
        val manifestFile: File,
        val packageFile: File,
        val assetCount: Int,
        val scriptCount: Int,
        val manifestHash: ContentHash,
        val packageBytes: Int,
    )

    private fun cook(
        dir: File,
        clean: Boolean,
    ): Pair<CookOutcome?, Diagnostics> {
        val (project, diagnostics) = validate(dir)
        if (project == null || diagnostics.hasErrors) return null to diagnostics
        val cookedDir = File(dir, ProjectLayout.COOKED_DIR)
        if (clean && cookedDir.exists()) cookedDir.deleteRecursively()
        cookedDir.mkdirs()
        val assets = project.assets()
        val scripts = project.scripts()
        val assetLines =
            assets.map { file ->
                val relative =
                    file
                        .relativeTo(File(dir, ProjectLayout.ASSETS_DIR))
                        .path
                        .replace(File.separatorChar, '/')
                val hash = ContentHash.of(file.readBytes())
                "$relative ${hash.hex} ${hash.byteLength}"
            }
        val scriptLines =
            scripts.map { script ->
                val relative =
                    script
                        .relativeTo(File(dir, ProjectLayout.SCRIPTS_DIR))
                        .path
                        .replace(File.separatorChar, '/')
                val hash = ContentHash.of(script.readBytes())
                "script $relative ${hash.hex} ${hash.byteLength}"
            }
        val manifestText =
            (
                listOf(
                    "ma3d-cook v${Toolchain.COOK_FORMAT_VERSION}",
                    "assets=${assets.size}",
                    "scripts=${scripts.size}",
                ) + assetLines + scriptLines
            ).joinToString("\n") + "\n"
        val manifestFile = File(cookedDir, ProjectLayout.MANIFEST_FILE)
        manifestFile.writeText(manifestText)
        val builder = PackageBuilder()
        for (asset in assets) {
            builder.add(
                "assets/" +
                    asset
                        .relativeTo(File(dir, ProjectLayout.ASSETS_DIR))
                        .path
                        .replace(File.separatorChar, '/'),
                "asset",
                asset.readBytes(),
                PackageCompression.DEFLATE,
            )
        }
        for (script in scripts) {
            builder.add(
                "scripts/" +
                    script
                        .relativeTo(File(dir, ProjectLayout.SCRIPTS_DIR))
                        .path
                        .replace(File.separatorChar, '/'),
                "script",
                script.readBytes(),
                PackageCompression.DEFLATE,
            )
        }
        val packageBytes = builder.build()
        // Verify what we just wrote: a cook that cannot be read back is
        // a toolchain bug, and it must fail here, not on a player's disk.
        val failures = AssetPackage.read(packageBytes).verify()
        check(failures.isEmpty()) { "cooked package failed verification: $failures" }
        val packageFile = File(cookedDir, ProjectLayout.PACKAGE_ARTIFACT)
        packageFile.writeBytes(packageBytes)
        return CookOutcome(
            project = project,
            diagnostics = diagnostics,
            manifestFile = manifestFile,
            packageFile = packageFile,
            assetCount = assets.size,
            scriptCount = scripts.size,
            manifestHash = ContentHash.ofText(manifestText),
            packageBytes = packageBytes.size,
        ) to diagnostics
    }

    fun cookProject(
        args: List<String>,
        workingDir: File,
        json: Boolean,
    ): CliResult {
        val options = Options.parse(args, cookSpecs)
        if (!options.isValid) return usageError("cook", options.errors, json)
        val dir = resolveProjectDir(options.positional.firstOrNull(), workingDir)
        val (outcome, diagnostics) = cook(dir, options.hasFlag("clean"))
        if (outcome == null) return checkFailure("cook", dir, diagnostics, json)
        if (json) {
            return CliResult(
                ExitCodes.OK,
                listOf(
                    jsonObj(
                        "command" to JsonValue.Str("cook"),
                        "ok" to JsonValue.Bool(true),
                        "project" to JsonValue.Str(outcome.project.name),
                        "assets" to JsonValue.Num(outcome.assetCount.toLong()),
                        "scripts" to JsonValue.Num(outcome.scriptCount.toLong()),
                        "manifest" to JsonValue.Str(outcome.manifestFile.path),
                        "manifestHash" to JsonValue.Str(outcome.manifestHash.hex),
                        "package" to JsonValue.Str(outcome.packageFile.path),
                        "packageBytes" to JsonValue.Num(outcome.packageBytes.toLong()),
                        "diagnostics" to diagnostics.toJson(),
                    ).render(),
                ),
            )
        }
        return CliResult(
            ExitCodes.OK,
            diagnostics.renderLines() +
                listOf(
                    "cooked ${outcome.assetCount} assets and ${outcome.scriptCount} scripts " +
                        "into ${File(dir, ProjectLayout.COOKED_DIR).path}",
                    "package: ${outcome.packageFile.path} (${outcome.packageBytes} bytes)",
                    "manifest hash: ${outcome.manifestHash.hex}",
                ),
        )
    }

    // -- build -------------------------------------------------------------

    fun buildProject(
        args: List<String>,
        workingDir: File,
        json: Boolean,
    ): CliResult {
        val options = Options.parse(args, buildSpecs)
        if (!options.isValid) return usageError("build", options.errors, json)
        val dir = resolveProjectDir(options.positional.firstOrNull(), workingDir)
        val (outcome, diagnostics) = cook(dir, clean = false)
        if (outcome == null) return checkFailure("build", dir, diagnostics, json)
        if (options.hasFlag("strict") && diagnostics.warnings.isNotEmpty()) {
            return checkFailure("build", dir, diagnostics, json)
        }
        val outputDir =
            options
                .value("output")
                ?.let { ProjectLayout.resolve(workingDir, it) }
                ?: File(dir, ProjectLayout.BUILD_DIR)
        outputDir.mkdirs()
        val builder = PackageBuilder()
        builder.addText(
            ProjectLayout.DESCRIPTOR_FILE,
            "descriptor",
            File(dir, ProjectLayout.DESCRIPTOR_FILE).readText(),
        )
        val packageManifest = File(dir, ProjectLayout.PACKAGE_FILE)
        if (packageManifest.isFile) {
            builder.addText(ProjectLayout.PACKAGE_FILE, "manifest", packageManifest.readText())
        }
        builder.add(
            "cooked/${ProjectLayout.MANIFEST_FILE}",
            "manifest",
            outcome.manifestFile.readBytes(),
            PackageCompression.DEFLATE,
        )
        for (asset in outcome.project.assets()) {
            builder.add(
                outcome.project.relativePath(asset),
                "asset",
                asset.readBytes(),
                PackageCompression.DEFLATE,
            )
        }
        for (script in outcome.project.scripts()) {
            builder.add(
                outcome.project.relativePath(script),
                "script",
                script.readBytes(),
                PackageCompression.DEFLATE,
            )
        }
        val artifactBytes = builder.build()
        val failures = AssetPackage.read(artifactBytes).verify()
        check(failures.isEmpty()) { "build artifact failed verification: $failures" }
        val artifact = File(outputDir, "${outcome.project.name}.ma3dpak")
        artifact.writeBytes(artifactBytes)
        val report =
            jsonObj(
                "command" to JsonValue.Str("build"),
                "ok" to JsonValue.Bool(true),
                "toolchain" to JsonValue.Str("${Toolchain.NAME} ${Toolchain.VERSION}"),
                "project" to outcome.project.toJson(),
                "artifact" to JsonValue.Str(artifact.path),
                "artifactBytes" to JsonValue.Num(artifactBytes.size.toLong()),
                "artifactHash" to JsonValue.Str(ContentHash.of(artifactBytes).hex),
                "manifestHash" to JsonValue.Str(outcome.manifestHash.hex),
                "assets" to JsonValue.Num(outcome.assetCount.toLong()),
                "scripts" to JsonValue.Num(outcome.scriptCount.toLong()),
                "diagnostics" to diagnostics.toJson(),
            )
        // Pin dependencies in the generated lockfile (ADR-0011).
        outcome.project.projectFile?.let { writeLockfile(dir, it) }
        val reportFile = File(outputDir, ProjectLayout.BUILD_REPORT_FILE)
        reportFile.writeText(report.renderPretty() + "\n")
        if (json) return CliResult(ExitCodes.OK, listOf(report.render()))
        return CliResult(
            ExitCodes.OK,
            diagnostics.renderLines() +
                listOf(
                    "built ${outcome.project.name}: ${artifact.path} (${artifactBytes.size} bytes)",
                    "assets=${outcome.assetCount} scripts=${outcome.scriptCount} " +
                        "manifest=${outcome.manifestHash.hex}",
                    "report: ${reportFile.path}",
                ),
        )
    }

    // -- run ---------------------------------------------------------------

    fun runProject(
        args: List<String>,
        workingDir: File,
        json: Boolean,
    ): CliResult {
        val options = Options.parse(args, runSpecs)
        if (!options.isValid) return usageError("run", options.errors, json)
        val framesText = options.value("frames")
        val frames = framesText?.toIntOrNull()
        if (framesText != null && (frames == null || frames < 0)) {
            return usageError("run", listOf("--frames needs a non-negative integer"), json)
        }
        val dtText = options.value("dt")
        val dt = dtText?.toDoubleOrNull()
        if (dtText != null && (dt == null || dt <= 0.0)) {
            return usageError("run", listOf("--dt needs a positive number of seconds"), json)
        }
        val dir = resolveProjectDir(options.positional.firstOrNull(), workingDir)
        val (project, diagnostics) = validate(dir)
        if (project == null || diagnostics.hasErrors) {
            return checkFailure("run", dir, diagnostics, json)
        }
        val step = dt ?: (1.0 / 60.0)
        val execution = executeEntry(dir, project, frames, step)
        val output = execution.output
        val failure = execution.failure
        val framesRun = execution.framesRun
        val exit = if (failure == null) ExitCodes.OK else ExitCodes.FAILURE
        if (json) {
            return CliResult(
                exit,
                listOf(
                    jsonObj(
                        "command" to JsonValue.Str("run"),
                        "ok" to JsonValue.Bool(failure == null),
                        "project" to JsonValue.Str(project.name),
                        "entry" to JsonValue.Str(project.descriptor.entry),
                        "frames" to JsonValue.Num(framesRun.toLong()),
                        "dt" to JsonValue.Real(step),
                        "output" to jsonStrings(output),
                        "error" to (failure?.let { JsonValue.Str(it) } ?: JsonValue.Null),
                    ).render(),
                ),
            )
        }
        val lines = output.toMutableList()
        if (frames != null && failure == null) {
            lines += "ran ${project.name}: main + $framesRun frame(s) at dt=$step"
        }
        if (failure != null) lines += "error: $failure"
        return CliResult(exit, lines)
    }

    private data class RunExecution(
        val output: List<String>,
        val failure: String?,
        val framesRun: Int,
    )

    /** Loads the entry script, calls main(), steps update(dt). */
    private fun executeEntry(
        dir: File,
        project: Ma3dProject,
        frames: Int?,
        step: Double,
    ): RunExecution {
        val module =
            ScriptModule(
                registry(),
                compileOptions =
                    CompileOptions(
                        optimizeLevel = 1,
                        moduleSource = FileModuleSource(File(dir, ProjectLayout.SCRIPTS_DIR).toPath()),
                    ),
            )
        var failure: String? = null
        when (val load = module.load(project.entryFile().readText())) {
            is LoadResult.CompileFailed -> failure = load.errors.joinToString("; ")
            is LoadResult.RuntimeFailed -> failure = load.error.message
            is LoadResult.Ok -> Unit
        }
        if (failure == null && "main" in module.functionNames()) {
            when (val result = module.call("main")) {
                is VmResult.Ok -> Unit
                is VmResult.Err -> failure = result.error.message
            }
        }
        var framesRun = 0
        if (failure == null && frames != null && frames > 0) {
            if ("update" !in module.functionNames()) {
                failure = "entry script has no update(dt) to step"
            } else {
                while (framesRun < frames && failure == null) {
                    when (val result = module.call("update", listOf(RotValue.FloatValue(step)))) {
                        is VmResult.Ok -> framesRun++
                        is VmResult.Err -> failure = result.error.message
                    }
                }
            }
        }
        return RunExecution(module.output, failure, framesRun)
    }

    // -- lock / migrate (ma3d.rot, ADR-0011) -------------------------------

    /** Writes ma3d.lock for [projectFile]; returns the lock file. */
    fun writeLockfile(
        dir: File,
        projectFile: Ma3dProjectFile,
    ): File {
        val hash = ContentHash.of(File(dir, ProjectLayout.PROJECT_FILE).readBytes()).hex
        val lockFile = File(dir, ProjectLayout.LOCK_FILE)
        lockFile.writeText(Ma3dLockfile.render(projectFile, hash))
        return lockFile
    }

    fun lockProject(
        args: List<String>,
        workingDir: File,
        json: Boolean,
    ): CliResult {
        val options = Options.parse(args, emptyList())
        if (!options.isValid) return usageError("lock", options.errors, json)
        val dir = resolveProjectDir(options.positional.firstOrNull(), workingDir)
        val sink = DiagnosticSink()
        val projectFile = Ma3dProject.loadProjectFile(dir, sink)
        val diagnostics = sink.build()
        if (projectFile == null) {
            val withHint =
                if (File(dir, ProjectLayout.PROJECT_FILE).isFile) {
                    diagnostics
                } else {
                    DiagnosticSink()
                        .also { hint ->
                            hint.error(
                                "E530",
                                "no ma3d.rot in ${dir.path}; run `ma3d migrate` to generate one",
                                ProjectLayout.PROJECT_FILE,
                            )
                            diagnostics.items.forEach { hint.add(it) }
                        }.build()
                }
            return checkFailure("lock", dir, withHint, json)
        }
        val lockFile = writeLockfile(dir, projectFile)
        if (json) {
            return CliResult(
                ExitCodes.OK,
                listOf(
                    jsonObj(
                        "command" to JsonValue.Str("lock"),
                        "ok" to JsonValue.Bool(true),
                        "lockfile" to JsonValue.Str(lockFile.path),
                        "dependencies" to JsonValue.Num(projectFile.dependencies.size.toLong()),
                        "diagnostics" to diagnostics.toJson(),
                    ).render(),
                ),
            )
        }
        return CliResult(
            ExitCodes.OK,
            diagnostics.renderLines() +
                listOf(
                    "locked ${projectFile.dependencies.size} dependencies into ${lockFile.path}",
                ),
        )
    }

    /**
     * Migrates a project to the current ma3d.rot schema: rewrites an
     * older ma3d.rot canonically, or generates ma3d.rot from the
     * legacy ma3d.project descriptor when none exists yet.
     */
    fun migrateProject(
        args: List<String>,
        workingDir: File,
        json: Boolean,
    ): CliResult {
        val options = Options.parse(args, emptyList())
        if (!options.isValid) return usageError("migrate", options.errors, json)
        val dir = resolveProjectDir(options.positional.firstOrNull(), workingDir)
        val sink = DiagnosticSink()
        val existing = Ma3dProject.loadProjectFile(dir, sink)
        val projectFile: Ma3dProjectFile
        val action: String
        if (existing != null) {
            projectFile = existing
            action = "rewrote ma3d.rot at schema ${Ma3dProjectFile.CURRENT_SCHEMA}"
        } else if (File(dir, ProjectLayout.PROJECT_FILE).isFile) {
            return checkFailure("migrate", dir, sink.build(), json)
        } else {
            val project =
                Ma3dProject.load(dir, sink)
                    ?: return checkFailure("migrate", dir, sink.build(), json)
            projectFile =
                Ma3dProjectFile(
                    name = project.descriptor.name ?: dir.name,
                    entry = project.descriptor.entry,
                    window = WindowSettings(title = project.descriptor.name ?: dir.name),
                )
            action = "generated ma3d.rot from ma3d.project"
        }
        val target = File(dir, ProjectLayout.PROJECT_FILE)
        target.writeText(projectFile.render())
        val lockFile = writeLockfile(dir, projectFile)
        val diagnostics = sink.build()
        if (json) {
            return CliResult(
                ExitCodes.OK,
                listOf(
                    jsonObj(
                        "command" to JsonValue.Str("migrate"),
                        "ok" to JsonValue.Bool(true),
                        "action" to JsonValue.Str(action),
                        "projectFile" to JsonValue.Str(target.path),
                        "lockfile" to JsonValue.Str(lockFile.path),
                        "schema" to JsonValue.Num(Ma3dProjectFile.CURRENT_SCHEMA.toLong()),
                        "diagnostics" to diagnostics.toJson(),
                    ).render(),
                ),
            )
        }
        return CliResult(
            ExitCodes.OK,
            diagnostics.renderLines() + listOf("$action: ${target.path}", "lockfile: ${lockFile.path}"),
        )
    }

    // -- clean / info ------------------------------------------------------

    fun cleanProject(
        args: List<String>,
        workingDir: File,
        json: Boolean,
    ): CliResult {
        val options = Options.parse(args, cleanSpecs)
        if (!options.isValid) return usageError("clean", options.errors, json)
        val dir = resolveProjectDir(options.positional.firstOrNull(), workingDir)
        if (!ProjectLayout.isProjectDir(dir)) {
            val message = "not a Ma3d project (no ma3d.project): ${dir.path}"
            return if (json) {
                CliResult(
                    ExitCodes.FAILURE,
                    listOf(
                        jsonObj(
                            "command" to JsonValue.Str("clean"),
                            "ok" to JsonValue.Bool(false),
                            "errors" to jsonStrings(listOf(message)),
                        ).render(),
                    ),
                )
            } else {
                CliResult(ExitCodes.FAILURE, listOf(message))
            }
        }
        val removed = mutableListOf<String>()
        for (sub in listOf(ProjectLayout.COOKED_DIR, ProjectLayout.BUILD_DIR)) {
            val target = File(dir, sub)
            if (target.exists()) {
                target.deleteRecursively()
                removed += sub
            }
        }
        return if (json) {
            CliResult(
                ExitCodes.OK,
                listOf(
                    jsonObj(
                        "command" to JsonValue.Str("clean"),
                        "ok" to JsonValue.Bool(true),
                        "path" to JsonValue.Str(dir.path),
                        "removed" to jsonStrings(removed),
                    ).render(),
                ),
            )
        } else if (removed.isEmpty()) {
            CliResult(ExitCodes.OK, listOf("nothing to clean in ${dir.path}"))
        } else {
            CliResult(ExitCodes.OK, listOf("cleaned ${removed.joinToString(", ")} in ${dir.path}"))
        }
    }

    fun infoProject(
        args: List<String>,
        workingDir: File,
        json: Boolean,
    ): CliResult {
        val options = Options.parse(args, infoSpecs)
        if (!options.isValid) return usageError("info", options.errors, json)
        val dir = resolveProjectDir(options.positional.firstOrNull(), workingDir)
        val sink = DiagnosticSink()
        val project =
            Ma3dProject.load(dir, sink)
                ?: return checkFailure("info", dir, sink.build(), json)
        if (json) {
            return CliResult(
                ExitCodes.OK,
                listOf(
                    jsonObj(
                        "command" to JsonValue.Str("info"),
                        "ok" to JsonValue.Bool(true),
                        "project" to project.toJson(),
                    ).render(),
                ),
            )
        }
        return CliResult(
            ExitCodes.OK,
            listOf(
                "project: ${project.name}",
                "path: ${dir.path}",
                "format: ${project.descriptor.version ?: "unknown"}",
                "template: ${project.descriptor.template ?: "unknown"}",
                "entry: ${project.descriptor.entry}",
                "ma3d.rot: " + (
                    project.projectFile?.let {
                        "schema ${it.schema}, version ${it.version}, " +
                            "${it.dependencies.size} dependencies, " +
                            "android=${it.targets.android.enabled}"
                    } ?: "missing (run `ma3d migrate`)"
                ),
                "scripts: ${project.scripts().size}",
                "assets: ${project.assets().size}",
                "tests: ${project.tests().size}",
            ),
        )
    }

    // -- shared ------------------------------------------------------------

    /**
     * Explicit argument wins; with no argument the project is discovered
     * by walking up from the working directory (Studio opens projects,
     * terminals cd into subdirectories of them).
     */
    fun resolveProjectDir(
        argument: String?,
        workingDir: File,
    ): File =
        if (argument != null) {
            ProjectLayout.resolve(workingDir, argument)
        } else {
            ProjectLayout.discover(workingDir) ?: workingDir
        }

    private fun checkFailure(
        command: String,
        dir: File,
        diagnostics: Diagnostics,
        json: Boolean,
    ): CliResult {
        if (json) {
            return CliResult(
                ExitCodes.FAILURE,
                listOf(
                    jsonObj(
                        "command" to JsonValue.Str(command),
                        "ok" to JsonValue.Bool(false),
                        "path" to JsonValue.Str(dir.path),
                        "diagnostics" to diagnostics.toJson(),
                    ).render(),
                ),
            )
        }
        val lines =
            diagnostics.items.map { diagnostic ->
                if (diagnostic.severity == Severity.ERROR) {
                    val where = diagnostic.path?.let { "$it: " } ?: ""
                    "problem: $where${diagnostic.message}"
                } else {
                    diagnostic.render()
                }
            }
        return CliResult(ExitCodes.FAILURE, lines + "$command failed: ${diagnostics.summary()}")
    }
}
