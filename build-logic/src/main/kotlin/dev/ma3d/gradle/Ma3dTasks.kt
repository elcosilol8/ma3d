package dev.ma3d.gradle

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File

/**
 * Base type of every Ma3d Gradle task: runs one Ma3d Toolchain
 * command (`check`, `cook`, `build`, `run`, `export`, ...) against
 * the project directory and fails the build on a non-zero exit,
 * surfacing the toolchain's own diagnostics in the Gradle log.
 *
 * Up-to-date checking is real Gradle up-to-date checking: the plugin
 * wires `ma3d.rot`, `ma3d.project`, `rot.toml`, `scripts/`, `assets/` and `tests/` trees as inputs and the cooked/build/export
 * directories (plus a captured log file) as outputs, so a second
 * `gradle build` with no changes is `UP-TO-DATE` instead of
 * re-cooking. `run`/`doctor`/`info` declare no outputs and always run.
 */
public abstract class Ma3dTask : DefaultTask() {
    /** Toolchain invocation prefix, e.g. `["ma3d"]`. */
    @get:Input
    public abstract val toolchainCommand: ListProperty<String>

    /** Toolchain command name: check/cook/build/run/export/... */
    @get:Input
    public abstract val command: Property<String>

    /** Extra arguments after the project directory. */
    @get:Input
    public abstract val arguments: ListProperty<String>

    /** Project directory passed to the toolchain. */
    @get:Internal
    public abstract val projectDirectory: DirectoryProperty

    /** Files whose change invalidates this task. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val inputFiles: ConfigurableFileCollection

    /** Captured toolchain output; also the up-to-date marker. */
    @get:OutputFile
    @get:Optional
    public abstract val logFile: RegularFileProperty

    init {
        group = "ma3d"
    }

    /** Full process command line for this task. */
    public fun commandLine(): List<String> =
        buildCommand(
            toolchainCommand = toolchainCommand.get(),
            command = command.get(),
            projectDirectory = projectDirectory.get().asFile,
            arguments = arguments.get(),
        )

    @TaskAction
    public fun execute() {
        val dir = projectDirectory.get().asFile
        if (!dir.isDirectory) {
            throw GradleException(
                "Ma3d project directory does not exist: ${dir.path} " +
                    "(set ma3d.projectDirectory or create the project with `ma3d new`)",
            )
        }
        executeCommand(dir)
    }

    /** Runs this task's toolchain invocation; script tasks override. */
    protected open fun executeCommand(dir: File) {
        val line = commandLine()
        val (exitCode, output) = runProcess(line, dir)
        output.forEach { logger.lifecycle(it) }
        writeLog(output)
        if (exitCode != 0) {
            throw GradleException(
                "Ma3d Toolchain command '${command.get()}' failed with exit code $exitCode " +
                    "(see diagnostics above; run `ma3d ${command.get()} ${dir.path}` to reproduce)",
            )
        }
    }

    /** Runs [line] in [dir], returning exit code and merged output lines. */
    protected fun runProcess(
        line: List<String>,
        dir: File,
    ): Pair<Int, List<String>> {
        logger.lifecycle("Ma3d: ${line.joinToString(" ")}")
        val process =
            try {
                ProcessBuilder(line)
                    .directory(dir)
                    .redirectErrorStream(true)
                    .start()
            } catch (error: java.io.IOException) {
                throw GradleException(
                    "Could not launch the Ma3d Toolchain (${line.firstOrNull()}): ${error.message}. " +
                        "Install the toolchain (`ma3d` on PATH), set the MA3D_TOOLCHAIN " +
                        "environment variable, or configure ma3d.toolchainCommand in the build script.",
                    error,
                )
            }
        val output = process.inputStream.bufferedReader().readLines()
        return process.waitFor() to output
    }

    protected fun writeLog(output: List<String>) {
        logFile.orNull?.asFile?.let { file ->
            file.parentFile?.mkdirs()
            file.writeText(output.joinToString("\n") + "\n")
        }
    }

    public companion object {
        /**
         * `toolchain + command + projectDir + arguments`. The project
         * directory is always explicit so the toolchain never has to
         * discover it upward from Gradle's working directory.
         */
        public fun buildCommand(
            toolchainCommand: List<String>,
            command: String,
            projectDirectory: File,
            arguments: List<String>,
        ): List<String> {
            require(toolchainCommand.isNotEmpty()) { "ma3d.toolchainCommand must not be empty" }
            return toolchainCommand + command + projectDirectory.absolutePath + arguments
        }
    }
}

/** `ma3dCheck`: validate the project and compile every Rotlang script. */
public abstract class Ma3dCheckTask : Ma3dTask()

/** `ma3dCook`: cook assets/scripts into `cooked/` (manifest + package). */
public abstract class Ma3dCookTask : Ma3dTask() {
    @get:OutputDirectory
    public abstract val cookedDirectory: DirectoryProperty
}

/**
 * `ma3dBuild`: check + cook + distributable `.ma3dpak` and report.
 * Outputs are the two files, not the whole build directory, so the
 * export directory nested under it never overlaps this task's outputs.
 */
public abstract class Ma3dBuildTask : Ma3dTask() {
    @get:OutputFile
    public abstract val artifactFile: RegularFileProperty

    @get:OutputFile
    public abstract val reportFile: RegularFileProperty

    @get:OutputDirectory
    public abstract val cookedDirectory: DirectoryProperty
}

/** `ma3dRun`: run the entry script (never up-to-date; it has effects). */
public abstract class Ma3dRunTask : Ma3dTask() {
    init {
        outputs.upToDateWhen { false }
    }
}

/** `ma3dExport`: AOT export to a native library via the Rust backend. */
public abstract class Ma3dExportTask : Ma3dTask() {
    @get:OutputDirectory
    public abstract val exportOutputDirectory: DirectoryProperty
}

/** `ma3dDoctor` / `ma3dInfo` / `ma3dLock` / `ma3dMigrate` / `ma3dClean`. */
public abstract class Ma3dToolchainTask : Ma3dTask() {
    init {
        outputs.upToDateWhen { false }
    }
}

/**
 * Per-script toolchain tasks: `ma3dFmt` (`ma3d rot fmt` over every
 * script) and `ma3dTest` (`ma3d rot test` over every test script).
 * The toolchain formats/tests one file per invocation, so the task
 * iterates the file collection in sorted order and aggregates the
 * outcome: every file is visited, failures are listed together.
 */
public abstract class Ma3dScriptTask : Ma3dTask() {
    /** Rotlang subcommand: `fmt` or `test`. */
    @get:Input
    public abstract val scriptCommand: Property<String>

    /** Scripts to process, in deterministic (sorted path) order. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val scriptFiles: ConfigurableFileCollection

    /**
     * fmt only: rewrite files in place (`--write`). When false the
     * task is a format check: it fails listing every file whose
     * formatted form differs from its current content.
     */
    @get:Input
    public abstract val write: Property<Boolean>

    override fun executeCommand(dir: File) {
        val files = scriptFiles.files.filter { it.isFile }.sortedBy { it.path }
        if (files.isEmpty()) {
            logger.lifecycle("Ma3d: no Rotlang scripts for ${scriptCommand.get()}, nothing to do")
            writeLog(emptyList())
            return
        }
        val failures = mutableListOf<String>()
        val allOutput = mutableListOf<String>()
        for (file in files) {
            val line =
                toolchainCommand.get() + listOf("rot", scriptCommand.get(), file.absolutePath) +
                    if (scriptCommand.get() == "fmt" && write.get()) listOf("--write") else emptyList()
            val (exitCode, output) = runProcess(line, dir)
            allOutput += output
            when {
                exitCode != 0 -> {
                    output.forEach { logger.lifecycle(it) }
                    failures += "${file.path} (exit $exitCode)"
                }
                scriptCommand.get() == "fmt" && !write.get() -> {
                    val formatted = output.joinToString("\n") + "\n"
                    if (formatted != file.readText()) {
                        failures += "${file.path} (not formatted; run gradle ma3dFmt with ma3d.fmt.write=true)"
                    }
                }
                else -> output.forEach { logger.lifecycle(it) }
            }
        }
        writeLog(allOutput)
        if (failures.isNotEmpty()) {
            throw GradleException(
                "Ma3d rot ${scriptCommand.get()} failed for ${failures.size} file(s):\n" +
                    failures.joinToString("\n") { "  - $it" },
            )
        }
    }
}

/** `ma3dFmt`: format (or format-check) every Rotlang script. */
public abstract class Ma3dFmtTask : Ma3dScriptTask() {
    init {
        outputs.upToDateWhen { false }
    }
}

/** `ma3dTest`: run Rotlang tests (`test*` functions) in tests/. */
public abstract class Ma3dTestTask : Ma3dScriptTask()
