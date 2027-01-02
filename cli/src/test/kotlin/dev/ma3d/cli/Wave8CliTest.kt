package dev.ma3d.cli

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Wave-8 toolchain commands: completions generated from help, project
 * stats, the scene graph, the verify CI gate (entry rule, lockfile,
 * determinism lint), the AOT export plan and template listing. All
 * offline and read-only against a real `ma3d new` project.
 */
public class Wave8CliTest {
    private fun tempDir(): File = Files.createTempDirectory("ma3d-wave8-test").toFile()

    private fun newProject(
        root: File,
        name: String = "my-game",
        template: String = "2d",
    ): File {
        val created =
            Ma3dCli.run(listOf("new", name, "--template", template), root)
        assertEquals(0, created.exitCode, created.lines.joinToString("\n"))
        return File(root, name)
    }

    @Test
    public fun completionsCoverEveryCommandInEveryShell() {
        val root = tempDir()
        for (shell in listOf("bash", "zsh", "fish", "powershell")) {
            val result = Ma3dCli.run(listOf("completions", shell), root)
            assertEquals(0, result.exitCode, "$shell: ${result.lines}")
            val text = result.lines.joinToString("\n")
            for (command in listOf("new", "check", "cook", "build", "run", "doctor", "lock", "verify", "stats")) {
                assertTrue(text.contains(command), "$shell completions miss $command")
            }
        }
        assertEquals(2, Ma3dCli.run(listOf("completions", "tcsh"), root).exitCode)
        assertEquals(2, Ma3dCli.run(listOf("completions"), root).exitCode)
        val json = Ma3dCli.run(listOf("completions", "bash", "--json"), root)
        assertEquals(0, json.exitCode)
        assertTrue(json.lines.single().contains("\"shell\":\"bash\""), json.lines.toString())
    }

    @Test
    public fun statsCensusesARealProject() {
        val root = tempDir()
        val project = newProject(root)
        val result = Ma3dCli.run(listOf("stats", project.path), root)
        assertEquals(0, result.exitCode, result.lines.joinToString("\n"))
        val text = result.lines.joinToString("\n")
        assertTrue(text.contains("scripts:"), text)
        assertTrue(text.contains("entry:"), text)
        assertTrue(text.contains("task markers"), text)
        val json = Ma3dCli.run(listOf("stats", project.path, "--json"), root)
        assertTrue(json.lines.single().contains("\"scriptLines\""), json.lines.toString())
        assertEquals(1, Ma3dCli.run(listOf("stats", File(root, "nope").path), root).exitCode)
    }

    @Test
    public fun graphFindsScenesEdgesAndDanglingTargets() {
        val root = tempDir()
        val project = newProject(root)
        File(project, "scripts/main.rot").writeText(
            """
            scene game {
                tick {
                    if (keyPressed("enter")) { scenePush("pause") }
                }
            }
            scene pause {
                tick {
                    if (keyPressed("escape")) { sceneGo("game") }
                }
            }
            scene credits {
                tick { }
            }
            """.trimIndent() + "\n",
        )
        val result = Ma3dCli.run(listOf("graph", project.path), root)
        assertEquals(0, result.exitCode, result.lines.joinToString("\n"))
        val text = result.lines.joinToString("\n")
        assertTrue(text.contains("scene game"), text)
        assertTrue(text.contains("scenePush-> pause"), text)
        assertTrue(text.contains("unreachable scene(s): credits"), text)

        val dot = Ma3dCli.run(listOf("graph", project.path, "--format", "dot"), root)
        assertEquals(0, dot.exitCode, dot.lines.joinToString("\n"))
        assertTrue(dot.lines.first().contains("digraph"), dot.lines.toString())

        File(project, "scripts/main.rot").appendText(
            "fun oops() { sceneGo(\"nowhere\") }\n",
        )
        val dangling = Ma3dCli.run(listOf("graph", project.path), root)
        assertEquals(1, dangling.exitCode, dangling.lines.joinToString("\n"))
        assertTrue(
            dangling.lines.any { it.contains("dangling") && it.contains("nowhere") },
            dangling.lines.toString(),
        )
    }

    @Test
    public fun verifyGatePassesCleanProjectAndCatchesProblems() {
        val root = tempDir()
        val project = newProject(root)
        val clean = Ma3dCli.run(listOf("verify", project.path), root)
        assertEquals(0, clean.exitCode, clean.lines.joinToString("\n"))
        assertTrue(clean.lines.any { it.contains("verify:") && it.contains("OK") })

        // Determinism lint: wall-clock in a gameplay script fails.
        File(project, "scripts/evil.rot").writeText(
            "fun cheat() { val now = currentTimeMillis() }\n",
        )
        val dirty = Ma3dCli.run(listOf("verify", project.path), root)
        assertEquals(1, dirty.exitCode, dirty.lines.joinToString("\n"))
        assertTrue(
            dirty.lines.any { it.contains("determinism") },
            dirty.lines.toString(),
        )
        File(project, "scripts/evil.rot").delete()

        // Entry rule: no scene game and no main fails the gate.
        File(project, "scripts/main.rot").writeText("fun helper() { }\n")
        val noEntry = Ma3dCli.run(listOf("verify", project.path), root)
        assertEquals(1, noEntry.exitCode, noEntry.lines.joinToString("\n"))
        assertTrue(noEntry.lines.any { it.contains("scene game") })

        // scene game satisfies the entry rule on its own.
        File(project, "scripts/main.rot").writeText("scene game {\n    tick { }\n}\n")
        val sceneEntry = Ma3dCli.run(listOf("verify", project.path), root)
        assertEquals(0, sceneEntry.exitCode, sceneEntry.lines.joinToString("\n"))
        assertTrue(sceneEntry.lines.any { it.contains("scene game declared") })
    }

    @Test
    public fun exportPlanIsADryRunWithRealNames() {
        val root = tempDir()
        val project = newProject(root)
        val plan = Ma3dCli.run(listOf("export-plan", project.path), root)
        assertEquals(0, plan.exitCode, plan.lines.joinToString("\n"))
        val text = plan.lines.joinToString("\n")
        assertTrue(text.contains("crate:"), text)
        assertTrue(text.contains("library:"), text)
        assertTrue(text.contains("dry run"), text)
        assertTrue(!File(project, "build").exists(), "plan must not compile or write")

        val windows =
            Ma3dCli.run(listOf("export-plan", project.path, "--target", "windows"), root)
        assertEquals(0, windows.exitCode, windows.lines.joinToString("\n"))
        assertTrue(
            windows.lines.any { it.contains(".dll") && it.contains("windows") },
            windows.lines.toString(),
        )
        assertEquals(
            2,
            Ma3dCli.run(listOf("export-plan", project.path, "--target", "amiga"), root).exitCode,
        )
    }

    @Test
    public fun templatesListAndShow() {
        val root = tempDir()
        val list = Ma3dCli.run(listOf("templates"), root)
        assertEquals(0, list.exitCode, list.lines.joinToString("\n"))
        for (id in ProjectTemplate.ids()) {
            assertTrue(list.lines.any { it.contains(id) }, "missing template $id")
        }
        val show = Ma3dCli.run(listOf("templates", "2d"), root)
        assertEquals(0, show.exitCode, show.lines.joinToString("\n"))
        assertTrue(show.lines.any { it.contains("scripts/main.rot") }, show.lines.toString())
        assertEquals(1, Ma3dCli.run(listOf("templates", "vr"), root).exitCode)
    }

    @Test
    public fun helpListsWave8Commands() {
        val root = tempDir()
        val help = Ma3dCli.run(listOf("help"), root)
        assertEquals(0, help.exitCode)
        val text = help.lines.joinToString("\n")
        for (command in listOf("completions", "stats", "graph", "verify", "export-plan", "templates")) {
            assertTrue(text.contains(command), "help misses $command")
            val topic = Ma3dCli.run(listOf("help", command), root)
            assertEquals(0, topic.exitCode, "help $command")
        }
    }

    @Test
    public fun elvishCompletionsAndMermaidGraph() {
        val root = tempDir()
        val elvish = Ma3dCli.run(listOf("completions", "elvish"), root)
        assertEquals(0, elvish.exitCode, elvish.lines.joinToString("\n"))
        assertTrue(elvish.lines.any { it.contains("arg-completer[ma3d]") })
        assertTrue(elvish.lines.any { it.contains("verify") })
        assertEquals(2, Ma3dCli.run(listOf("completions", "tcsh"), root).exitCode)

        val project = newProject(root)
        File(project, "scripts/main.rot").writeText(
            "scene game {\n    tick { sceneGo(\"menu\") }\n}\n" +
                "scene menu {\n    tick { scenePush(\"pause\") }\n}\n",
        )
        val mermaid =
            Ma3dCli.run(listOf("graph", project.path, "--format", "mermaid"), root)
        assertEquals(1, mermaid.exitCode, "pause is dangling: " + mermaid.lines)
        assertTrue(mermaid.lines.first().contains("flowchart LR"), mermaid.lines.toString())
        assertTrue(mermaid.lines.any { it.contains("pause (missing)") }, mermaid.lines.toString())
        assertEquals(
            2,
            Ma3dCli.run(listOf("graph", project.path, "--format", "svg"), root).exitCode,
        )
    }
}
