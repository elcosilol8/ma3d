package dev.ma3d.gradle

import org.gradle.testfixtures.ProjectBuilder
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class Ma3dPluginTest {
    private fun tempDir(): File = Files.createTempDirectory("ma3d-plugin-test").toFile()

    private fun writeProject(dir: File) {
        File(dir, "ma3d.rot").writeText(
            """
            project {
                schema = 1
                name = "demo-game"
                version = "0.1.0"
                entry = "scripts/main.rot"
            }
            build {
                output = "dist"
            }
            profiles {
                debug { optimize = 0 }
                release { optimize = 2 }
            }
            """.trimIndent(),
        )
        File(dir, "scripts").mkdirs()
        File(dir, "scripts/main.rot").writeText("fun main() { print(1) }\n")
        File(dir, "assets").mkdirs()
    }

    @Test
    public fun appliesWithMa3dRotDefaultsAndRegistersTasks() {
        val dir = tempDir()
        writeProject(dir)
        val project =
            ProjectBuilder
                .builder()
                .withProjectDir(dir)
                .withName("fallback")
                .build()
        project.pluginManager.apply("dev.ma3d")

        val extension = project.extensions.getByType(Ma3dExtension::class.java)
        assertEquals("demo-game", extension.projectName.get())
        assertEquals("scripts/main.rot", extension.entry.get())
        assertEquals(File(dir, "dist"), extension.outputDirectory.get().asFile)
        assertEquals("demo-game", extension.rotFile?.name)
        assertTrue(extension.toolchainCommand.get().isNotEmpty())
        assertEquals(false, extension.strict.get())
        assertEquals("host", extension.export.target.get())
        assertEquals("release", extension.export.profile.get())
        assertEquals(
            File(dir, "dist/export/host"),
            extension.export.outputDirectory
                .get()
                .asFile,
        )

        for (name in Ma3dPlugin.TASK_NAMES) {
            val task = project.tasks.findByName(name)
            assertTrue(task != null, "task $name registered")
            assertEquals("ma3d", task.group)
        }
        val checkDependencies =
            project.tasks
                .getByName("check")
                .dependsOn
                .map { it.toString() }
        assertTrue(checkDependencies.any { "ma3dCheck" in it }, "check wires ma3dCheck: $checkDependencies")
        val assembleDependencies =
            project.tasks
                .getByName("assemble")
                .dependsOn
                .map { it.toString() }
        assertTrue(
            assembleDependencies.any { "ma3dBuild" in it },
            "assemble wires ma3dBuild: $assembleDependencies",
        )
    }

    @Test
    public fun defaultsWithoutMa3dRotAndExtensionOverridesWin() {
        val dir = tempDir()
        val project =
            ProjectBuilder
                .builder()
                .withProjectDir(dir)
                .withName("plain-game")
                .build()
        project.pluginManager.apply("dev.ma3d")
        val extension = project.extensions.getByType(Ma3dExtension::class.java)
        assertEquals("plain-game", extension.projectName.get())
        assertEquals("scripts/main.rot", extension.entry.get())
        assertEquals(File(dir, "build"), extension.outputDirectory.get().asFile)
        assertEquals(null, extension.rotFile)

        extension.projectName.set("renamed")
        extension.strict.set(true)
        extension.toolchainCommand.set(listOf("java", "-jar", "ma3d.jar"))
        extension.run.frames.set(600)
        extension.run.dt.set(0.5)
        extension.export.target.set("windows")
        extension.export.emitOnly.set(true)

        val check = project.tasks.named("ma3dCheck", Ma3dCheckTask::class.java).get()
        assertTrue("--strict" in check.commandLine(), "check command: ${check.commandLine()}")
        val run = project.tasks.named("ma3dRun", Ma3dRunTask::class.java).get()
        val runLine = run.commandLine()
        assertEquals(listOf("java", "-jar", "ma3d.jar", "run"), runLine.take(4))
        assertTrue("--frames" in runLine && "600" in runLine, "run command: $runLine")
        assertTrue("--dt" in runLine && "0.5" in runLine, "run command: $runLine")
        val export = project.tasks.named("ma3dExport", Ma3dExportTask::class.java).get()
        val exportLine = export.commandLine()
        assertTrue("--target" in exportLine && "windows" in exportLine, "export: $exportLine")
        assertTrue("--emit-only" in exportLine, "export: $exportLine")
        assertEquals(
            File(dir, "build/export/windows"),
            extension.export.outputDirectory
                .get()
                .asFile,
            "export output follows the target",
        )
    }

    @Test
    public fun taskInputsCoverProjectFiles() {
        val dir = tempDir()
        writeProject(dir)
        File(dir, "assets/sprite.txt").writeText("sprite")
        File(dir, "tests").mkdirs()
        File(dir, "tests/main_test.rot").writeText("fun testOk() { assertTrue(true) }\n")
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        project.pluginManager.apply("dev.ma3d")
        val check = project.tasks.named("ma3dCheck", Ma3dCheckTask::class.java).get()
        val inputNames =
            check.inputFiles.files
                .map { it.name }
                .toSet()
        assertTrue("ma3d.rot" in inputNames, "inputs: $inputNames")
        assertTrue("main.rot" in inputNames, "inputs: $inputNames")
        assertTrue("sprite.txt" in inputNames, "inputs: $inputNames")
        assertTrue("main_test.rot" in inputNames, "inputs: $inputNames")
        val build = project.tasks.named("ma3dBuild", Ma3dBuildTask::class.java).get()
        assertEquals(
            "demo-game.ma3dpak",
            build.artifactFile
                .get()
                .asFile.name,
        )
        assertEquals(
            "build-report.json",
            build.reportFile
                .get()
                .asFile.name,
        )
        assertEquals(File(dir, "cooked"), build.cookedDirectory.get().asFile)
    }

    @Test
    public fun commandLineShapeIsStable() {
        val line =
            Ma3dTask.buildCommand(
                toolchainCommand = listOf("ma3d"),
                command = "build",
                projectDirectory = File("/games/demo"),
                arguments = listOf("--output", "/games/demo/dist", "--strict"),
            )
        assertEquals(
            listOf("ma3d", "build", "/games/demo", "--output", "/games/demo/dist", "--strict"),
            line,
        )
    }
}
