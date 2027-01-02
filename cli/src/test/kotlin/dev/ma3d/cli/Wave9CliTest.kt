package dev.ma3d.cli

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Wave-9 toolchain commands: lint (L9xx), the script dependency
 * graph with cycle detection, the i18n census, the a11y lint,
 * add-scene scaffolding in the D2 identity, and the release gate
 * that composes them. All against a real `ma3d new` project.
 */
public class Wave9CliTest {
    private fun tempDir(): File = Files.createTempDirectory("ma3d-wave9-test").toFile()

    private fun newProject(
        root: File,
        name: String = "my-game",
    ): File {
        val created = Ma3dCli.run(listOf("new", name, "--template", "2d"), root)
        assertEquals(0, created.exitCode, created.lines.joinToString("\n"))
        return File(root, name)
    }

    private fun writeScript(
        project: File,
        relative: String,
        text: String,
    ) {
        val file = File(project, relative)
        file.parentFile.mkdirs()
        file.writeText(text)
    }

    @Test
    public fun lintFindsStyleAndStructureProblems() {
        val root = tempDir()
        val project = newProject(root)
        val longLine = "val x = \"" + "a".repeat(150) + "\""
        writeScript(
            project,
            "scripts/messy.rot",
            "scene game {\n    tick { }\n}\n$longLine\nval y = 1 \n\tval z = 2\n",
        )
        val result = Ma3dCli.run(listOf("lint", project.path), root)
        val text = result.lines.joinToString("\n")
        assertTrue(text.contains("L901"), text)
        assertTrue(text.contains("L902"), text)
        assertTrue(text.contains("L903"), text)
        // Warnings alone pass; --strict promotes them.
        assertEquals(0, result.exitCode, text)
        assertEquals(1, Ma3dCli.run(listOf("lint", project.path, "--strict"), root).exitCode)
        val json = Ma3dCli.run(listOf("lint", project.path, "--json"), root)
        assertTrue(json.lines.single().contains("\"warnings\""), json.lines.toString())
    }

    @Test
    public fun lintDuplicateDeclarationIsAnError() {
        val texts =
            listOf(
                "scripts/a.rot" to "fun helper(): Int = 1\n",
                "scripts/b.rot" to "fun helper(): Int = 2\n",
            )
        val findings = Wave9Commands.lintFindings(texts)
        assertTrue(findings.any { it.code == "L905" && it.error }, findings.toString())
        val clean = Wave9Commands.lintFindings(listOf("scripts/a.rot" to "fun helper(): Int = 1\n"))
        assertTrue(clean.isEmpty(), clean.toString())
    }

    @Test
    public fun depsGraphEdgesFormatsAndCycles() {
        val root = tempDir()
        val project = newProject(root)
        writeScript(project, "scripts/main.rot", "scene game {\n    tick { helper() }\n}\n")
        writeScript(project, "scripts/util.rot", "fun helper(): Int = 1\n")
        val result = Ma3dCli.run(listOf("deps", project.path), root)
        assertEquals(0, result.exitCode, result.lines.joinToString("\n"))
        val text = result.lines.joinToString("\n")
        assertTrue(text.contains("scripts/main.rot -> scripts/util.rot (helper)"), text)
        val dot = Ma3dCli.run(listOf("deps", project.path, "--format", "dot"), root)
        assertTrue(dot.lines.joinToString("\n").contains("digraph ma3d_deps"))
        val mermaid = Ma3dCli.run(listOf("deps", project.path, "--format", "mermaid"), root)
        assertTrue(mermaid.lines.joinToString("\n").contains("flowchart LR"))
        assertEquals(2, Ma3dCli.run(listOf("deps", project.path, "--format", "png"), root).exitCode)

        // A call cycle between scripts fails the command.
        writeScript(project, "scripts/util.rot", "fun helper(): Int = mainHelper()\n")
        writeScript(
            project,
            "scripts/main.rot",
            "scene game {\n    tick { helper() }\n}\nfun mainHelper(): Int = 2\n",
        )
        val cyclic = Ma3dCli.run(listOf("deps", project.path), root)
        assertEquals(1, cyclic.exitCode, cyclic.lines.joinToString("\n"))
        assertTrue(cyclic.lines.joinToString("\n").contains("cycle:"))
    }

    @Test
    public fun i18nCensusCountsPairsAndUntranslated() {
        val texts =
            listOf(
                "scripts/main.rot" to
                    "val a = tr(\"Play\", \"Jugar\")\n" +
                    "val b = tr(\"Settings\", \"Settings\")\n" +
                    "fun draw() { drawText(0.0, 0.0, \"Hardcoded\", 20.0, \"#fff\", 1) }\n",
            )
        val census = Wave9Commands.i18nCensus(texts)
        assertEquals(2, census.pairs)
        assertEquals(1, census.untranslated.size)
        assertEquals(50, census.coveragePercent)
        assertEquals(1, census.bareDrawStrings)

        val root = tempDir()
        val project = newProject(root)
        writeScript(project, "scripts/main.rot", "scene game {\n    tick { }\n}\nval a = tr(\"Play\", \"Play\")\n")
        val relaxed = Ma3dCli.run(listOf("i18n", project.path), root)
        assertEquals(0, relaxed.exitCode, relaxed.lines.joinToString("\n"))
        assertTrue(relaxed.lines.joinToString("\n").contains("coverage 0%"))
        assertEquals(1, Ma3dCli.run(listOf("i18n", project.path, "--strict"), root).exitCode)
    }

    @Test
    public fun a11yLintFlagsTinyTextAndMissingHooks() {
        val findings =
            Wave9Commands.a11yFindings(
                listOf(
                    "scripts/main.rot" to
                        "fun draw() { drawText(0.0, 0.0, \"tiny\", 9.0, \"#fff\", 1) }\n",
                ),
            )
        assertTrue(findings.any { it.code == "A901" && it.error }, findings.toString())
        assertTrue(findings.any { it.code == "A902" }, findings.toString())
        assertTrue(findings.any { it.code == "A903" }, findings.toString())
        assertTrue(findings.any { it.code == "A904" }, findings.toString())

        val clean =
            Wave9Commands.a11yFindings(
                listOf(
                    "scripts/main.rot" to
                        "var reducedFlash = 0\nvar textScale = 1.0\nvar highContrastHud = 0\n" +
                        "fun draw() { drawText(0.0, 0.0, \"ok\", 18.0, \"#fff\", 1) }\n",
                ),
            )
        assertTrue(clean.isEmpty(), clean.toString())

        val root = tempDir()
        val project = newProject(root)
        val result = Ma3dCli.run(listOf("a11y", project.path), root)
        assertTrue(result.lines.joinToString("\n").contains("a11y my-game"))
    }

    @Test
    public fun addSceneScaffoldsD2SceneAndRefusesDuplicates() {
        val root = tempDir()
        val project = newProject(root)
        val result = Ma3dCli.run(listOf("add-scene", "credits", project.path), root)
        assertEquals(0, result.exitCode, result.lines.joinToString("\n"))
        val created = File(project, "scripts/credits.rot")
        assertTrue(created.isFile)
        val source = created.readText()
        assertTrue(source.contains("scene credits"), source)
        assertTrue(source.contains("#000000"), source)
        assertTrue(source.contains("#ffffff"), source)
        assertTrue(source.contains("scenePop()"), source)
        // The graph now sees the new (unreachable) scene.
        val graph = Ma3dCli.run(listOf("graph", project.path), root)
        assertTrue(graph.lines.joinToString("\n").contains("credits"), graph.lines.toString())
        // Duplicates and bad names are refused.
        assertEquals(1, Ma3dCli.run(listOf("add-scene", "credits", project.path), root).exitCode)
        assertEquals(2, Ma3dCli.run(listOf("add-scene", "9bad", project.path), root).exitCode)
        assertEquals(2, Ma3dCli.run(listOf("add-scene"), root).exitCode)
        val json = Ma3dCli.run(listOf("add-scene", "pause", project.path, "--json"), root)
        assertEquals(0, json.exitCode, json.lines.toString())
        assertTrue(json.lines.single().contains("\"scene\":\"pause\""), json.lines.toString())
    }

    @Test
    public fun releaseGateComposesEveryGate() {
        val root = tempDir()
        val project = newProject(root)
        val result = Ma3dCli.run(listOf("release", project.path), root)
        val text = result.lines.joinToString("\n")
        assertTrue(text.contains("release gate for my-game"), text)
        assertTrue(text.contains("verify"), text)
        assertTrue(text.contains("lint"), text)
        assertTrue(text.contains("i18n"), text)
        assertTrue(text.contains("a11y"), text)
        assertTrue(text.contains("release:"), text)
        val json = Ma3dCli.run(listOf("release", project.path, "--json"), root)
        assertTrue(json.lines.single().contains("\"failedGates\""), json.lines.toString())

        // A duplicate declaration breaks lint, so the gate is not ready.
        writeScript(project, "scripts/a.rot", "fun helper(): Int = 1\n")
        writeScript(project, "scripts/b.rot", "fun helper(): Int = 2\n")
        val broken = Ma3dCli.run(listOf("release", project.path), root)
        assertEquals(1, broken.exitCode, broken.lines.joinToString("\n"))
        assertTrue(broken.lines.joinToString("\n").contains("NOT READY"))
        assertFalse(broken.lines.joinToString("\n").contains("release: READY"))
    }

    @Test
    public fun helpAndCompletionsCoverWave9Commands() {
        val root = tempDir()
        val help = Ma3dCli.run(listOf("help"), root)
        val text = help.lines.joinToString("\n")
        for (command in listOf("lint", "deps", "i18n", "a11y", "add-scene", "release")) {
            assertTrue(text.contains(command), "help misses $command")
            val commandHelp = Ma3dCli.run(listOf("help", command), root)
            assertEquals(0, commandHelp.exitCode, command)
        }
        val completions = Ma3dCli.run(listOf("completions", "bash"), root)
        assertTrue(completions.lines.joinToString("\n").contains("add-scene"))
    }
}
