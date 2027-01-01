package dev.ma3d.cli

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class ProjectFileTest {
    private fun tempDir(): File = Files.createTempDirectory("ma3d-project-file-test").toFile()

    private fun evaluate(source: String): Pair<Ma3dProjectFile?, Diagnostics> {
        val sink = DiagnosticSink()
        val file = DeclarativeProjectFileEvaluator.evaluate(source, sink)
        return file to sink.build()
    }

    @Test
    public fun parsesFullExample() {
        val (file, diagnostics) =
            evaluate(
                """
                // comment
                project {
                    schema = 1
                    name = "my-game"
                    version = "1.2.3"
                    entry = "scripts/game.rot"
                }
                window { title = "My Game" width = 1920 height = 1080 fullscreen = true }
                render { backend = vulkan msaa = 8 hdr = true maxFps = 144 }
                physics { gravity = [0.0, -9.8, 0.0] tickRate = 120 substeps = 2 }
                targets {
                    desktop { enabled = true }
                    android {
                        enabled = true
                        minSdk = 26
                        targetSdk = 35
                        orientation = portrait
                        applicationId = "dev.ma3d.mygame"
                    }
                }
                assets { include = ["assets/**", "data/*.json"] compression = lz77 }
                dependencies {
                    rotlang("core-utils", "1.2.0")
                    rotlang("ui-kit", "0.4.0")
                }
                build { output = "dist" cook = false exportAndroid = true }
                profiles {
                    debug { optimize = 0 debugSymbols = true }
                    release { optimize = 3 debugSymbols = false }
                }
                """.trimIndent(),
            )
        assertFalse(diagnostics.hasErrors, "diagnostics: ${diagnostics.renderLines()}")
        assertNotNull(file)
        assertEquals("my-game", file.name)
        assertEquals("1.2.3", file.version)
        assertEquals("scripts/game.rot", file.entry)
        assertEquals(1920, file.window.width)
        assertTrue(file.window.fullscreen)
        assertEquals("vulkan", file.render.backend)
        assertEquals(8, file.render.msaa)
        assertEquals(listOf(0.0, -9.8, 0.0), file.physics.gravity)
        assertEquals(120, file.physics.tickRate)
        assertTrue(file.targets.android.enabled)
        assertEquals("portrait", file.targets.android.orientation)
        assertEquals(listOf("assets/**", "data/*.json"), file.assets.include)
        assertEquals("lz77", file.assets.compression)
        assertEquals(2, file.dependencies.size)
        assertEquals("dist", file.build.output)
        assertEquals(3, file.profile("release")?.optimize)
    }

    @Test
    public fun defaultsFillMissingSections() {
        val (file, diagnostics) = evaluate("project { name = \"demo\" }\n")
        assertNotNull(file)
        assertEquals(Ma3dProjectFile.CURRENT_SCHEMA, file.schema)
        assertEquals(1280, file.window.width)
        assertTrue(file.targets.desktop.enabled)
        assertFalse(file.targets.android.enabled)
        assertEquals(2, file.profiles.size)
        assertTrue(diagnostics.warnings.any { it.code == "W520" })
    }

    @Test
    public fun sandboxRejectsExecutableRotlang() {
        val cases =
            listOf(
                "fn main() { print(1) }",
                "project { name = \"x\" } let speed = 4",
                "import { clamp } from \"math\"",
                "window { width = 1280 + 10 }",
                "window { width = computeWidth() }",
                "dependencies { evil(\"x\") }",
                "build { output = env.HOME }",
            )
        for (source in cases) {
            val (file, diagnostics) = evaluate(source)
            assertNull(file, "should reject: $source")
            assertTrue(diagnostics.hasErrors, "should error: $source")
        }
        val (_, fnDiagnostics) = evaluate("fn main() { print(1) }")
        assertTrue(fnDiagnostics.errors.any { it.code == "E510" })
    }

    @Test
    public fun schemaErrorsAreClear() {
        val cases =
            mapOf(
                "render { msaa = 3 }" to "msaa",
                "window { width = -5 }" to "width",
                "window { width = \"wide\" }" to "integer",
                "physics { gravity = [0.0, -9.8] }" to "3 components",
                "targets { android { minSdk = 19 } }" to "minSdk",
                "targets { android { minSdk = 30 targetSdk = 28 } }" to "targetSdk",
                "render { backend = \"metal\" }" to "backend",
                "project { version = \"soon\" }" to "version",
                "project { name = \"bad name\" }" to "name",
                "profiles { release { optimize = 9 } }" to "optimize",
                "unknown { x = 1 }" to "unknown section",
                "window { width = 800 width = 900 }" to "duplicate",
                "dependencies { rotlang(\"a\", \"1\") rotlang(\"a\", \"2\") }" to "duplicate",
            )
        for ((source, expected) in cases) {
            val (file, diagnostics) = evaluate(source)
            assertNull(file, "should reject: $source")
            assertTrue(
                diagnostics.errors.any { expected in it.message },
                "expected '$expected' in ${diagnostics.renderLines()} for: $source",
            )
        }
    }

    @Test
    public fun unknownKeysWarnButLoad() {
        val (file, diagnostics) =
            evaluate(
                "project { schema = 1 name = \"demo\" futureSetting = true }\n",
            )
        assertNotNull(file)
        assertFalse(diagnostics.hasErrors)
        assertTrue(diagnostics.warnings.any { it.code == "W521" })
    }

    @Test
    public fun renderRoundTrips() {
        val original =
            ProjectTemplate.THREE_D.projectFile("demo").copy(
                dependencies = listOf(RotlangDependency("ui-kit", "0.4.0")),
            )
        val (parsed, diagnostics) = evaluate(original.render())
        assertFalse(diagnostics.hasErrors, "diagnostics: ${diagnostics.renderLines()}")
        assertEquals(original, parsed)
        // Canonical rendering is a fixed point.
        assertEquals(original.render(), parsed?.render())
    }

    @Test
    public fun migrationStampsCurrentSchema() {
        val (file, diagnostics) =
            evaluate(
                "project { schema = 0 name = \"old\" version = \"0.1.0\" }\n",
            )
        assertNotNull(file)
        assertEquals(Ma3dProjectFile.CURRENT_SCHEMA, file.schema)
        assertTrue(diagnostics.items.any { it.code == "I501" })
        val (future, futureDiagnostics) =
            evaluate(
                "project { schema = 99 name = \"future\" }\n",
            )
        assertNull(future)
        assertTrue(futureDiagnostics.errors.any { it.code == "E501" })
    }

    @Test
    public fun templatesGenerateMa3dRot() {
        for (template in ProjectTemplate.entries) {
            val root = tempDir()
            val created =
                Ma3dCli.run(
                    listOf("new", "demo", "--template", template.id),
                    root,
                )
            assertEquals(0, created.exitCode, "lines: ${created.lines}")
            val projectFile = File(root, "demo/ma3d.rot")
            assertTrue(projectFile.isFile, "template ${template.id} generates ma3d.rot")
            val (parsed, diagnostics) = evaluate(projectFile.readText())
            assertFalse(diagnostics.hasErrors, "diagnostics: ${diagnostics.renderLines()}")
            assertEquals("demo", parsed?.name)
            val check = Ma3dCli.run(listOf("check", "demo"), root)
            assertEquals(0, check.exitCode, "template ${template.id}: ${check.lines}")
            val info = Ma3dCli.run(listOf("info", "demo", "--json"), root)
            assertTrue("\"projectFile\"" in info.lines[0])
            assertTrue("\"schema\":1" in info.lines[0])
        }
    }

    @Test
    public fun lockAndMigrateCommands() {
        val root = tempDir()
        // Legacy project without ma3d.rot.
        val project = File(root, "legacy")
        File(project, "scripts").mkdirs()
        File(project, "assets").mkdirs()
        File(project, "scripts/main.rot").writeText("fn main() { print(1) }\n")
        File(project, "ma3d.project").writeText("name=legacy\nversion=1\n")

        val checkBefore = Ma3dCli.run(listOf("check", "legacy"), root)
        assertTrue(
            checkBefore.lines.any { "ma3d migrate" in it },
            "lines: ${checkBefore.lines}",
        )
        assertEquals(1, Ma3dCli.run(listOf("lock", "legacy"), root).exitCode)

        val migrate = Ma3dCli.run(listOf("migrate", "legacy"), root)
        assertEquals(0, migrate.exitCode, "lines: ${migrate.lines}")
        assertTrue(File(project, "ma3d.rot").isFile)
        assertTrue(File(project, "ma3d.lock").isFile)
        assertTrue(File(project, "ma3d.lock").readText().contains("Do not edit"))

        // Add a dependency, lock becomes stale, re-lock pins it.
        val rot = File(project, "ma3d.rot")
        rot.writeText(rot.readText() + "\ndependencies {\n    rotlang(\"ui-kit\", \"0.4.0\")\n}\n")
        val staleCheck = Ma3dCli.run(listOf("check", "legacy"), root)
        assertTrue(staleCheck.lines.any { "stale" in it }, "lines: ${staleCheck.lines}")
        val lock = Ma3dCli.run(listOf("lock", "legacy", "--json"), root)
        assertEquals(0, lock.exitCode, "lines: ${lock.lines}")
        assertTrue("\"dependencies\":1" in lock.lines[0])
        val lockText = File(project, "ma3d.lock").readText()
        assertTrue("ui-kit" in lockText)
        assertTrue("0.4.0" in lockText)
        val checkAfter = Ma3dCli.run(listOf("check", "legacy"), root)
        assertFalse(checkAfter.lines.any { "stale" in it })
    }

    @Test
    public fun projectLoadsFromMa3dRotAlone() {
        val root = tempDir()
        assertEquals(0, Ma3dCli.run(listOf("new", "demo"), root).exitCode)
        val project = File(root, "demo")
        assertTrue(File(project, "ma3d.project").delete())
        val check = Ma3dCli.run(listOf("check", "demo"), root)
        assertEquals(0, check.exitCode, "lines: ${check.lines}")
        val run = Ma3dCli.run(listOf("run", "demo"), root)
        assertEquals(0, run.exitCode, "lines: ${run.lines}")
        // Discovery from a subdirectory also finds ma3d.rot.
        val nested = File(project, "scripts")
        assertEquals(0, Ma3dCli.run(listOf("check"), nested).exitCode)
    }

    @Test
    public fun invalidMa3dRotFailsCheck() {
        val root = tempDir()
        assertEquals(0, Ma3dCli.run(listOf("new", "demo"), root).exitCode)
        File(root, "demo/ma3d.rot").writeText("render { msaa = 7 }\n")
        val check = Ma3dCli.run(listOf("check", "demo", "--json"), root)
        assertEquals(1, check.exitCode)
        assertTrue("E520" in check.lines[0], "json: ${check.lines[0]}")
        assertTrue("ma3d.rot" in check.lines[0])
    }
}
