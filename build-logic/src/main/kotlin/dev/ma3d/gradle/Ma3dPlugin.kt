package dev.ma3d.gradle

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.TaskProvider
import org.gradle.language.base.plugins.LifecycleBasePlugin
import java.io.File

/**
 * The `dev.ma3d` Gradle plugin: build a Ma3d game from Gradle, the
 * way Godot/Unreal projects build from their IDEs, without giving up
 * the one toolchain Studio and CI use.
 *
 * ```kotlin
 * plugins { id("dev.ma3d") }
 * ```
 *
 * Tasks (group `ma3d`): `ma3dCheck`, `ma3dCook`, `ma3dBuild`,
 * `ma3dRun`, `ma3dExport` (AOT native library), `ma3dDoctor`,
 * `ma3dInfo`, `ma3dLock`, `ma3dMigrate`, `ma3dClean`. Lifecycle
 * wiring follows Gradle conventions: `check` depends on `ma3dCheck`,
 * `assemble` on `ma3dBuild`, so plain `gradle build` validates,
 * cooks and packages the game with real up-to-date checking.
 *
 * Defaults are read from the project's `ma3d.rot` (ADR-0011) at apply
 * time and can be overridden through the `ma3d { ... }` extension
 * (see [Ma3dExtension]). Every task shells out to the Ma3d Toolchain
 * binary (`ma3d` on PATH, `$MA3D_TOOLCHAIN`, or
 * `ma3d.toolchainCommand`), so there is exactly one implementation of
 * check/cook/build/run/export: the toolchain's.
 *
 * Distribution today is the composite build (`includeBuild`) or a
 * local plugin jar: Ma3d is not published to the Gradle Plugin Portal
 * or Maven yet (no domain/namespace claim, Emanuel's decision), and
 * this plugin does not pretend otherwise.
 */
public class Ma3dPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        project.pluginManager.apply(LifecycleBasePlugin::class.java)
        val extension = project.extensions.create("ma3d", Ma3dExtension::class.java)
        val rotFile = Ma3dRotFile.read(File(project.projectDir, "ma3d.rot"))
        extension.rotFile = rotFile
        rotFile?.warnings?.forEach { warning -> project.logger.warn("Ma3d: $warning") }
        applyConventions(project, extension, rotFile)
        registerTasks(project, extension)
    }

    private fun applyConventions(
        project: Project,
        extension: Ma3dExtension,
        rotFile: Ma3dRotFile?,
    ) {
        extension.projectName.convention(rotFile?.name ?: project.name)
        extension.projectDirectory.convention(project.layout.projectDirectory)
        extension.entry.convention(rotFile?.entry ?: "scripts/main.rot")
        extension.toolchainCommand.convention(
            project.providers
                .environmentVariable("MA3D_TOOLCHAIN")
                .map { listOf(it) }
                .orElse(listOf("ma3d")),
        )
        extension.strict.convention(false)
        extension.jsonOutput.convention(false)
        extension.outputDirectory.convention(
            extension.projectDirectory.dir(rotFile?.buildOutput ?: "build"),
        )
        extension.export.target.convention("host")
        extension.export.profile.convention("release")
        extension.export.entry.convention("library")
        extension.export.emitOnly.convention(false)
        extension.fmt.write.convention(false)
        extension.export.outputDirectory.convention(
            extension.outputDirectory.dir(
                extension.export.target.map { target -> "export/$target" },
            ),
        )
    }

    private fun registerTasks(
        project: Project,
        extension: Ma3dExtension,
    ) {
        val check = registerCheck(project, extension)
        val cook = registerCook(project, extension)
        val build = registerBuild(project, extension)
        registerRun(project, extension)
        registerExport(project, extension)
        registerFmt(project, extension)
        val test = registerTest(project, extension)
        registerSimple(project, extension, "ma3dDoctor", "doctor", "Check the Ma3d environment (JDK, rustc, project).")
        registerSimple(project, extension, "ma3dInfo", "info", "Describe the Ma3d project.")
        registerSimple(project, extension, "ma3dLock", "lock", "Generate ma3d.lock from ma3d.rot.")
        registerSimple(project, extension, "ma3dMigrate", "migrate", "Migrate/generate ma3d.rot at the current schema.")
        registerSimple(project, extension, "ma3dClean", "clean", "Remove cooked/ and build/ outputs.")

        project.tasks.named(LifecycleBasePlugin.CHECK_TASK_NAME).configure(
            object : org.gradle.api.Action<org.gradle.api.Task> {
                override fun execute(task: org.gradle.api.Task) {
                    task.dependsOn(check)
                    task.dependsOn(test)
                }
            },
        )
        project.tasks.named(LifecycleBasePlugin.ASSEMBLE_TASK_NAME).configure(
            object : org.gradle.api.Action<org.gradle.api.Task> {
                override fun execute(task: org.gradle.api.Task) {
                    task.dependsOn(build)
                }
            },
        )
        // Cook is part of build already; keep the task graph honest
        // when both are requested explicitly.
        build.configure(
            object : org.gradle.api.Action<Ma3dBuildTask> {
                override fun execute(task: Ma3dBuildTask) {
                    task.mustRunAfter(cook)
                }
            },
        )
    }

    private fun <T : Ma3dTask> registerTask(
        project: Project,
        name: String,
        type: Class<T>,
        configure: (T) -> Unit,
    ): TaskProvider<T> {
        val provider = project.tasks.register(name, type)
        provider.configure(
            object : org.gradle.api.Action<T> {
                override fun execute(task: T) {
                    configure(task)
                }
            },
        )
        return provider
    }

    private fun registerCheck(
        project: Project,
        extension: Ma3dExtension,
    ): TaskProvider<Ma3dCheckTask> =
        registerTask(project, "ma3dCheck", Ma3dCheckTask::class.java) { task ->
            task.description = "Validate the Ma3d project and compile every Rotlang script."
            configureCommon(project, extension, task, "check")
            task.arguments.addAll(
                extension.strict.map { strict -> if (strict) listOf("--strict") else emptyList() },
            )
            task.logFile.convention(logFile(extension, "check"))
        }

    private fun registerCook(
        project: Project,
        extension: Ma3dExtension,
    ): TaskProvider<Ma3dCookTask> =
        registerTask(project, "ma3dCook", Ma3dCookTask::class.java) { task ->
            task.description = "Cook assets and scripts into cooked/ (manifest + package)."
            configureCommon(project, extension, task, "cook")
            task.cookedDirectory.convention(extension.projectDirectory.dir("cooked"))
            task.logFile.convention(logFile(extension, "cook"))
        }

    private fun registerBuild(
        project: Project,
        extension: Ma3dExtension,
    ): TaskProvider<Ma3dBuildTask> =
        registerTask(project, "ma3dBuild", Ma3dBuildTask::class.java) { task ->
            task.description = "Check + cook + distributable .ma3dpak and build report."
            configureCommon(project, extension, task, "build")
            task.arguments.addAll(
                extension.outputDirectory.map { output -> listOf("--output", output.asFile.absolutePath) },
            )
            task.arguments.addAll(
                extension.strict.map { strict -> if (strict) listOf("--strict") else emptyList() },
            )
            task.artifactFile.convention(
                extension.outputDirectory.file(
                    extension.projectName.map { name -> "$name.ma3dpak" },
                ),
            )
            task.reportFile.convention(extension.outputDirectory.file("build-report.json"))
            task.cookedDirectory.convention(extension.projectDirectory.dir("cooked"))
            task.logFile.convention(logFile(extension, "build"))
        }

    private fun registerRun(
        project: Project,
        extension: Ma3dExtension,
    ): TaskProvider<Ma3dRunTask> =
        registerTask(project, "ma3dRun", Ma3dRunTask::class.java) { task ->
            task.description = "Run the entry script (main, plus optional fixed frames)."
            configureCommon(project, extension, task, "run")
            task.arguments.addAll(
                extension.run.frames
                    .map { frames -> listOf("--frames", frames.toString()) }
                    .orElse(emptyList()),
            )
            task.arguments.addAll(
                extension.run.dt
                    .map { dt -> listOf("--dt", dt.toString()) }
                    .orElse(emptyList()),
            )
        }

    private fun registerExport(
        project: Project,
        extension: Ma3dExtension,
    ): TaskProvider<Ma3dExportTask> =
        registerTask(project, "ma3dExport", Ma3dExportTask::class.java) { task ->
            task.description = "AOT export: Rotlang -> Rust -> native library (.so/.dll/.dylib)."
            configureCommon(project, extension, task, "export")
            val export = extension.export
            task.arguments.addAll(export.target.map { listOf("--target", it) })
            task.arguments.addAll(export.profile.map { listOf("--profile", it) })
            task.arguments.addAll(export.entry.map { listOf("--entry", it) })
            task.arguments.addAll(
                export.crateName.map { listOf("--crate-name", it) }.orElse(emptyList()),
            )
            task.arguments.addAll(
                export.rustc.map { listOf("--rustc", it) }.orElse(emptyList()),
            )
            task.arguments.addAll(
                export.emitOnly.map { emitOnly -> if (emitOnly) listOf("--emit-only") else emptyList() },
            )
            task.arguments.addAll(
                export.outputDirectory.map { output -> listOf("--output", output.asFile.absolutePath) },
            )
            task.exportOutputDirectory.convention(export.outputDirectory)
            task.logFile.convention(logFile(extension, "export"))
        }

    private fun registerFmt(
        project: Project,
        extension: Ma3dExtension,
    ): TaskProvider<Ma3dFmtTask> =
        registerTask(project, "ma3dFmt", Ma3dFmtTask::class.java) { task ->
            task.description = "Format Rotlang scripts, or check formatting when ma3d.fmt.write is false."
            configureCommon(project, extension, task, "fmt")
            task.scriptCommand.convention("fmt")
            task.write.convention(extension.fmt.write)
            task.scriptFiles.from(scriptTrees(project, extension, includeTests = true))
        }

    private fun registerTest(
        project: Project,
        extension: Ma3dExtension,
    ): TaskProvider<Ma3dTestTask> =
        registerTask(project, "ma3dTest", Ma3dTestTask::class.java) { task ->
            task.description = "Run Rotlang tests (test* functions) under tests/."
            configureCommon(project, extension, task, "test")
            task.scriptCommand.convention("test")
            task.write.convention(false)
            task.scriptFiles.from(
                extension.projectDirectory.dir("tests").map { tests ->
                    project.fileTree(mapOf("dir" to tests, "includes" to listOf("**/*.rot")))
                },
            )
            task.logFile.convention(logFile(extension, "test"))
        }

    private fun scriptTrees(
        project: Project,
        extension: Ma3dExtension,
        includeTests: Boolean,
    ): List<org.gradle.api.provider.Provider<out org.gradle.api.file.FileTree>> {
        val trees =
            mutableListOf(
                extension.projectDirectory.dir("scripts").map { scripts ->
                    project.fileTree(mapOf("dir" to scripts, "includes" to listOf("**/*.rot")))
                },
            )
        if (includeTests) {
            trees +=
                extension.projectDirectory.dir("tests").map { tests ->
                    project.fileTree(mapOf("dir" to tests, "includes" to listOf("**/*.rot")))
                }
        }
        return trees
    }

    private fun registerSimple(
        project: Project,
        extension: Ma3dExtension,
        taskName: String,
        command: String,
        description: String,
    ): TaskProvider<Ma3dToolchainTask> =
        registerTask(project, taskName, Ma3dToolchainTask::class.java) { task ->
            task.description = description
            configureCommon(project, extension, task, command)
        }

    /**
     * Shared wiring: toolchain command, project directory, `--json`,
     * and the input file set every Ma3d task depends on. Inputs are
     * file trees, so scripts/assets added later are picked up without
     * reconfiguring the build.
     */
    private fun configureCommon(
        project: Project,
        extension: Ma3dExtension,
        task: Ma3dTask,
        command: String,
    ) {
        task.command.convention(command)
        task.toolchainCommand.convention(extension.toolchainCommand)
        task.projectDirectory.convention(extension.projectDirectory)
        task.arguments.addAll(
            extension.jsonOutput.map { json -> if (json) listOf("--json") else emptyList() },
        )
        val projectDir = extension.projectDirectory
        task.inputFiles.from(
            projectDir.file("ma3d.rot"),
            projectDir.file("ma3d.project"),
            projectDir.file("rot.toml"),
            projectDir.dir("scripts").map { scripts -> project.fileTree(scripts) },
            projectDir.dir("assets").map { assets -> project.fileTree(assets) },
            projectDir.dir("tests").map { tests -> project.fileTree(tests) },
        )
    }

    private fun logFile(
        extension: Ma3dExtension,
        name: String,
    ): Provider<org.gradle.api.file.RegularFile> = extension.projectDirectory.file(".gradle/ma3d/$name.log")

    public companion object {
        /** Task names this plugin registers, in documentation order. */
        public val TASK_NAMES: List<String> =
            listOf(
                "ma3dCheck",
                "ma3dCook",
                "ma3dBuild",
                "ma3dRun",
                "ma3dExport",
                "ma3dDoctor",
                "ma3dInfo",
                "ma3dLock",
                "ma3dMigrate",
                "ma3dClean",
            )
    }
}
