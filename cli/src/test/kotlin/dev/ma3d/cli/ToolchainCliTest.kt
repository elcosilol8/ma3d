package dev.ma3d.cli

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public class ToolchainCliTest {
    private fun tempDir(): File = Files.createTempDirectory("ma3d-toolchain-test").toFile()

    private fun newProject(
        root: File,
        name: String = "demo",
        template: String = "2d",
    ): File {
        val result = Ma3dCli.run(listOf("new", name, "--template", template), root)
        assertEquals(0, result.exitCode, "lines: ${result.lines}")
        return File(root, name)
    }

    @Test
    public fun versionAndHelpSurfaces() {
        val root = tempDir()
        val version = Ma3dCli.run(listOf("version"), root)
        assertEquals(0, version.exitCode)
        assertTrue(version.lines.first().contains("Ma3d Toolchain"))
        assertTrue(version.lines.first().contains("Ma3d Studio"))
        assertEquals(0, Ma3dCli.run(listOf("--version"), root).exitCode)
        assertEquals(0, Ma3dCli.run(listOf("-V"), root).exitCode)

        val versionJson = Ma3dCli.run(listOf("version", "--json"), root)
        assertEquals(1, versionJson.lines.size)
        assertTrue(versionJson.lines[0].startsWith("{"))
        assertTrue("\"version\":\"${Toolchain.VERSION}\"" in versionJson.lines[0])

        val help = Ma3dCli.run(listOf("help"), root)
        assertEquals(0, help.exitCode)
        for (command in listOf("new", "check", "build", "cook", "run", "doctor", "version")) {
            assertTrue(help.lines.any { it.trimStart().startsWith(command) }, "help lists $command")
        }
        val buildHelp = Ma3dCli.run(listOf("help", "build"), root)
        assertEquals(0, buildHelp.exitCode)
        assertTrue(buildHelp.lines.any { "--output" in it })
        val commandHelp = Ma3dCli.run(listOf("cook", "--help"), root)
        assertEquals(0, commandHelp.exitCode)
        assertTrue(commandHelp.lines.any { "usage: ma3d cook" in it })
        assertEquals(2, Ma3dCli.run(listOf("help", "nope"), root).exitCode)
        assertEquals(2, Ma3dCli.run(emptyList(), root).exitCode)
    }

    @Test
    public fun unknownCommandSuggestsClosest() {
        val root = tempDir()
        val result = Ma3dCli.run(listOf("chek"), root)
        assertEquals(2, result.exitCode)
        assertTrue(result.lines.any { "did you mean `ma3d check`" in it }, "lines: ${result.lines}")
        val json = Ma3dCli.run(listOf("chek", "--json"), root)
        assertEquals(2, json.exitCode)
        assertTrue("\"suggestion\":\"check\"" in json.lines[0])
    }

    @Test
    public fun newTemplatesAllCheckAndRun() {
        for (template in ProjectTemplate.entries) {
            val root = tempDir()
            val project = newProject(root, "game-${template.id}", template.id)
            assertTrue(File(project, "ma3d.project").isFile)
            assertTrue(File(project, "rot.toml").isFile)
            assertTrue(File(project, "scripts/main.rot").isFile)
            assertTrue(File(project, "tests/main_test.rot").isFile)
            assertTrue(
                File(project, "README.md").readText().contains("Ma3d Studio") ||
                    File(project, "README.md").readText().contains("ma3d"),
            )
            val descriptor = File(project, "ma3d.project").readText()
            assertTrue("template=${template.id}" in descriptor)
            val check = Ma3dCli.run(listOf("check", project.name), root)
            assertEquals(0, check.exitCode, "template ${template.id}: ${check.lines}")
            val run = Ma3dCli.run(listOf("run", project.name), root)
            assertEquals(0, run.exitCode, "template ${template.id}: ${run.lines}")
            assertTrue(run.lines.any { "hello from" in it }, "lines: ${run.lines}")
            val frames = Ma3dCli.run(listOf("run", project.name, "--frames", "120"), root)
            assertEquals(0, frames.exitCode, "template ${template.id}: ${frames.lines}")
            assertTrue(frames.lines.any { "120 frame(s)" in it })
        }
    }

    @Test
    public fun newValidationAndForce() {
        val root = tempDir()
        assertEquals(2, Ma3dCli.run(listOf("new"), root).exitCode)
        assertEquals(2, Ma3dCli.run(listOf("new", "bad name!"), root).exitCode)
        assertEquals(2, Ma3dCli.run(listOf("new", "demo", "--template", "vr"), root).exitCode)
        assertEquals(2, Ma3dCli.run(listOf("new", "demo", "--bogus"), root).exitCode)
        File(root, "empty-dir").mkdirs()
        assertEquals(1, Ma3dCli.run(listOf("new", "empty-dir"), root).exitCode)
        assertEquals(0, Ma3dCli.run(listOf("new", "empty-dir", "--force"), root).exitCode)
        // --force never overwrites a non-empty directory.
        assertEquals(1, Ma3dCli.run(listOf("new", "empty-dir", "--force"), root).exitCode)
        val json = Ma3dCli.run(listOf("new", "json-game", "--json"), root)
        assertEquals(0, json.exitCode)
        assertTrue("\"template\":\"empty\"" in json.lines[0])
        assertTrue("\"ok\":true" in json.lines[0])
    }

    @Test
    public fun checkDiagnosticsAreStructured() {
        val root = tempDir()
        val project = newProject(root)
        File(project, "scripts/broken.rot").writeText("fn main( { print(1) }\n")
        val human = Ma3dCli.run(listOf("check", "demo"), root)
        assertEquals(1, human.exitCode)
        assertTrue(human.lines.any { it.startsWith("problem:") }, "lines: ${human.lines}")
        val json = Ma3dCli.run(listOf("check", "demo", "--json"), root)
        assertEquals(1, json.exitCode)
        assertEquals(1, json.lines.size)
        assertTrue("\"ok\":false" in json.lines[0])
        assertTrue("\"code\":\"E301\"" in json.lines[0], "json: ${json.lines[0]}")
        assertTrue("scripts/broken.rot" in json.lines[0])
    }

    @Test
    public fun checkStrictFailsOnWarnings() {
        val root = tempDir()
        val project = newProject(root)
        // Removing tests/ leaves a warning, not an error.
        File(project, "tests").deleteRecursively()
        assertEquals(0, Ma3dCli.run(listOf("check", "demo"), root).exitCode)
        assertEquals(1, Ma3dCli.run(listOf("check", "demo", "--strict"), root).exitCode)
    }

    @Test
    public fun descriptorProblemsReported() {
        val root = tempDir()
        val project = File(root, "weird")
        File(project, "scripts").mkdirs()
        File(project, "assets").mkdirs()
        File(project, "scripts/main.rot").writeText("fn main() { print(1) }\n")
        File(project, "ma3d.project").writeText("version=99\nbogus line\nunknown=1\n")
        val json = Ma3dCli.run(listOf("check", "weird", "--json"), root)
        assertEquals(1, json.exitCode)
        assertTrue("\"code\":\"E203\"" in json.lines[0], "no name: ${json.lines[0]}")
        assertTrue("\"code\":\"E206\"" in json.lines[0], "future format: ${json.lines[0]}")
        assertTrue("\"code\":\"E201\"" in json.lines[0], "malformed: ${json.lines[0]}")
        assertTrue("\"code\":\"W202\"" in json.lines[0], "unknown key: ${json.lines[0]}")
    }

    @Test
    public fun cookAndBuildAreDeterministicAndPackaged() {
        val root = tempDir()
        val project = newProject(root)
        File(project, "assets/level.txt").writeText("level data")
        File(project, "assets/blob.bin").writeBytes(ByteArray(512) { (it % 251).toByte() })

        val cook = Ma3dCli.run(listOf("cook", "demo"), root)
        assertEquals(0, cook.exitCode, "lines: ${cook.lines}")
        val manifest = File(project, "cooked/manifest.txt").readText()
        assertTrue(manifest.startsWith("ma3d-cook v1\n"))
        assertTrue("assets=2" in manifest, "manifest: $manifest")
        val cookedPackage = File(project, "cooked/package.ma3dpak").readBytes()
        assertTrue(cookedPackage.isNotEmpty())

        assertEquals(0, Ma3dCli.run(listOf("cook", "demo", "--clean"), root).exitCode)
        assertEquals(manifest, File(project, "cooked/manifest.txt").readText())
        assertTrue(cookedPackage.contentEquals(File(project, "cooked/package.ma3dpak").readBytes()))

        val build = Ma3dCli.run(listOf("build", "demo"), root)
        assertEquals(0, build.exitCode, "lines: ${build.lines}")
        val artifact = File(project, "build/demo.ma3dpak")
        assertTrue(artifact.isFile)
        val report = File(project, "build/build-report.json").readText()
        assertTrue("\"artifactHash\"" in report)
        assertTrue("Ma3d Toolchain" in report)
        val firstBytes = artifact.readBytes()
        assertEquals(0, Ma3dCli.run(listOf("build", "demo"), root).exitCode)
        assertTrue(firstBytes.contentEquals(artifact.readBytes()))

        val buildJson = Ma3dCli.run(listOf("build", "demo", "--json"), root)
        assertEquals(0, buildJson.exitCode)
        assertEquals(1, buildJson.lines.size)
        assertTrue("\"ok\":true" in buildJson.lines[0])

        val customOut = Ma3dCli.run(listOf("build", "demo", "--output", "dist"), root)
        assertEquals(0, customOut.exitCode, "lines: ${customOut.lines}")
        assertTrue(File(root, "dist/demo.ma3dpak").isFile)
    }

    @Test
    public fun buildFailsWhenCheckFails() {
        val root = tempDir()
        val project = newProject(root)
        File(project, "scripts/main.rot").writeText("fn main() { let x: Int = \"text\" }\n")
        val build = Ma3dCli.run(listOf("build", "demo"), root)
        assertEquals(1, build.exitCode)
        assertFalse(File(project, "build/demo.ma3dpak").exists())
    }

    @Test
    public fun runProjectFramesDtAndErrors() {
        val root = tempDir()
        newProject(root)
        val json = Ma3dCli.run(listOf("run", "demo", "--frames", "60", "--json"), root)
        assertEquals(0, json.exitCode, "json: ${json.lines}")
        assertTrue("\"frames\":60" in json.lines[0])
        assertTrue("hello from demo" in json.lines[0])
        assertEquals(2, Ma3dCli.run(listOf("run", "demo", "--frames", "-3"), root).exitCode)
        assertEquals(2, Ma3dCli.run(listOf("run", "demo", "--frames", "many"), root).exitCode)
        assertEquals(2, Ma3dCli.run(listOf("run", "demo", "--dt", "0"), root).exitCode)
        assertEquals(1, Ma3dCli.run(listOf("run", "missing-project"), root).exitCode)
        // Single-script form still routes to the Rotlang runner.
        val script = Ma3dCli.run(listOf("run", "demo/scripts/main.rot"), root)
        assertEquals(0, script.exitCode, "lines: ${script.lines}")
        assertTrue(script.lines.any { "hello from demo" in it })
        val scriptJson = Ma3dCli.run(listOf("run", "demo/scripts/main.rot", "--json"), root)
        assertEquals(0, scriptJson.exitCode)
        assertTrue("\"lines\"" in scriptJson.lines[0])
    }

    @Test
    public fun projectDiscoveryFromSubdirectory() {
        val root = tempDir()
        val project = newProject(root)
        val nested = File(project, "scripts")
        val check = Ma3dCli.run(listOf("check"), nested)
        assertEquals(0, check.exitCode, "lines: ${check.lines}")
        val info = Ma3dCli.run(listOf("info", "--json"), nested)
        assertEquals(0, info.exitCode)
        assertTrue("\"name\":\"demo\"" in info.lines[0])
        val infoHuman = Ma3dCli.run(listOf("info"), project)
        assertTrue(infoHuman.lines.any { it == "project: demo" })
        assertTrue(infoHuman.lines.any { it.startsWith("scripts:") })
    }

    @Test
    public fun cleanOnlyRemovesOutputs() {
        val root = tempDir()
        val project = newProject(root)
        assertEquals(0, Ma3dCli.run(listOf("build", "demo"), root).exitCode)
        assertTrue(File(project, "cooked").isDirectory)
        assertTrue(File(project, "build").isDirectory)
        val clean = Ma3dCli.run(listOf("clean", "demo"), root)
        assertEquals(0, clean.exitCode)
        assertFalse(File(project, "cooked").exists())
        assertFalse(File(project, "build").exists())
        assertTrue(File(project, "scripts/main.rot").isFile)
        assertEquals(0, Ma3dCli.run(listOf("clean", "demo"), root).exitCode)
        // Refuses to clean a directory that is not a project.
        val notProject = File(root, "elsewhere")
        File(notProject, "build").mkdirs()
        assertEquals(1, Ma3dCli.run(listOf("clean", "elsewhere"), root).exitCode)
        assertTrue(File(notProject, "build").isDirectory)
    }

    @Test
    public fun doctorReportsEnvironment() {
        val root = tempDir()
        newProject(root)
        val doctor = Ma3dCli.run(listOf("doctor", "demo"), root)
        assertEquals(0, doctor.exitCode, "lines: ${doctor.lines}")
        assertTrue(doctor.lines.any { it.startsWith("[ok] toolchain:") })
        assertTrue(doctor.lines.any { it.startsWith("[ok] java:") || it.startsWith("[warn] java:") })
        assertTrue(doctor.lines.any { "android-sdk" in it })
        val json = Ma3dCli.run(listOf("doctor", "demo", "--json"), root)
        assertEquals(0, json.exitCode)
        assertTrue("\"checks\"" in json.lines[0])
        assertEquals(2, Ma3dCli.run(listOf("doctor", "--bogus"), root).exitCode)
    }
}
