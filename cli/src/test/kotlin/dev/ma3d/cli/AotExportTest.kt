package dev.ma3d.cli

import dev.ma3d.rotlang.aot.AotEntry
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public class AotExportTest {
    private fun tempDir(): File = Files.createTempDirectory("ma3d-export-test").toFile()

    private val source: String = "fun main(): Int { return 40 + 2 }\n"

    /** Fake rustc: reports a version, writes the -o artifact, records calls. */
    private class FakeRustc(
        private val failCompile: Boolean = false,
    ) : ProcessRunner {
        val calls: MutableList<List<String>> = mutableListOf()

        override fun run(
            command: List<String>,
            workingDir: File,
            timeoutSeconds: Long,
        ): ProcessOutcome {
            calls += command
            if ("--version" in command) {
                return ProcessOutcome(0, listOf("rustc 1.81.0 (fake)"), emptyList())
            }
            if (failCompile) {
                return ProcessOutcome(
                    1,
                    emptyList(),
                    listOf("error[E0308]: mismatched types", "  --> src/lib.rs:1:1"),
                )
            }
            val outputIndex = command.indexOf("-o")
            val artifact = File(command[outputIndex + 1])
            artifact.parentFile.mkdirs()
            artifact.writeBytes(byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 1, 2, 3))
            return ProcessOutcome(0, emptyList(), emptyList())
        }
    }

    private fun fakeRustcFile(root: File): File {
        val rustc = File(root, "fake-rustc")
        rustc.writeText("#!/bin/sh\nexit 0\n")
        rustc.setExecutable(true)
        return rustc
    }

    @Test
    public fun exportPackagesNativeLibrary() {
        val root = tempDir()
        val rustc = fakeRustcFile(root)
        val fake = FakeRustc()
        val engine = AotExportEngine(runner = fake, env = emptyMap(), osName = "Linux", arch = "amd64")
        val outputDir = File(root, "export/linux")
        val result =
            engine.export(
                AotExportRequest(
                    sourceName = "scripts/main.rot",
                    sourceText = source,
                    crateName = "demo_game",
                    target = ExportTarget.LINUX,
                    outputDir = outputDir,
                    rustcPath = rustc.path,
                ),
            )
        assertTrue(result.ok, "diagnostics: ${result.diagnostics}")
        assertEquals("libdemo_game.so", result.artifactFile?.name)
        assertTrue(result.artifactFile?.isFile == true)
        assertTrue(File(outputDir, "src/lib.rs").readText().contains("ma3d_rot_init"))
        assertTrue(File(outputDir, "Cargo.toml").readText().contains("cdylib"))
        assertTrue(File(outputDir, "include/demo_game.h").readText().contains("ma3d_rot_abi_version"))
        assertTrue(File(outputDir, "EXPORT.md").readText().contains("cargo build --release"))
        val report = File(outputDir, "export-report.json").readText()
        assertTrue("\"artifactHash\"" in report)
        assertTrue("\"targetTriple\": \"x86_64-unknown-linux-gnu\"" in report)
        assertTrue("\"rustcVersion\": \"rustc 1.81.0 (fake)\"" in report)
        assertEquals(listOf("main"), result.functions)
        val compile = fake.calls.last()
        assertTrue("--crate-type" in compile && "cdylib" in compile)
        assertTrue("opt-level=2" in compile.joinToString(" "))
        assertTrue("--target" in compile && "x86_64-unknown-linux-gnu" in compile)
    }

    @Test
    public fun exportTargetsAndBinaryEntry() {
        assertEquals("game.dll", ExportTarget.WINDOWS.libraryFileName("game"))
        assertEquals("libgame.dylib", ExportTarget.MACOS.libraryFileName("game"))
        assertEquals("libgame.so", ExportTarget.LINUX.libraryFileName("game"))
        assertEquals("game.exe", ExportTarget.WINDOWS.binaryFileName("game"))
        assertEquals("x86_64-pc-windows-msvc", ExportTarget.WINDOWS.triple("amd64"))
        assertEquals("aarch64-apple-darwin", ExportTarget.MACOS.triple("arm64"))
        assertEquals(ExportTarget.WINDOWS, ExportTarget.HOST.resolved("Windows 11"))
        assertEquals(ExportTarget.MACOS, ExportTarget.HOST.resolved("Mac OS X"))
        assertEquals(ExportTarget.LINUX, ExportTarget.HOST.resolved("Linux"))

        val root = tempDir()
        val fake = FakeRustc()
        val engine = AotExportEngine(runner = fake, env = emptyMap(), osName = "Windows 11", arch = "amd64")
        val result =
            engine.export(
                AotExportRequest(
                    sourceName = "main.rot",
                    sourceText = source,
                    crateName = "demo",
                    entry = AotEntry.INITIALIZER_AND_MAIN,
                    profile = ExportProfile.DEBUG,
                    outputDir = File(root, "out"),
                    rustcPath = fakeRustcFile(root).path,
                ),
            )
        assertTrue(result.ok, "diagnostics: ${result.diagnostics}")
        assertEquals("demo.exe", result.artifactFile?.name)
        val compile = fake.calls.last().joinToString(" ")
        assertTrue("--crate-type bin" in compile)
        assertTrue("opt-level=0" in compile)
        assertFalse("--target" in compile, "host target passes no --target: $compile")
    }

    @Test
    public fun emitOnlyNeedsNoRustc() {
        val root = tempDir()
        val engine =
            AotExportEngine(
                runner = FakeRustc(),
                env = mapOf("PATH" to File(root, "empty").path),
                osName = "Linux",
            )
        val result =
            engine.export(
                AotExportRequest(
                    sourceName = "main.rot",
                    sourceText = source,
                    crateName = "demo",
                    outputDir = File(root, "out"),
                    emitOnly = true,
                ),
            )
        assertTrue(result.ok)
        assertEquals(null, result.artifactFile)
        assertTrue(File(root, "out/src/lib.rs").isFile)
        assertTrue(result.diagnostics.any { it.code == "I601" })
    }

    @Test
    public fun missingRustcIsE602ButCrateIsWritten() {
        val root = tempDir()
        val engine =
            AotExportEngine(
                runner = FakeRustc(),
                env = mapOf("PATH" to File(root, "empty").path),
                osName = "Linux",
            )
        val result =
            engine.export(
                AotExportRequest(
                    sourceName = "main.rot",
                    sourceText = source,
                    crateName = "demo",
                    outputDir = File(root, "out"),
                    rustcPath = File(root, "no-such-rustc").path,
                ),
            )
        assertFalse(result.ok)
        assertTrue(result.diagnostics.any { it.code == "E602" })
        assertTrue(result.diagnostics.any { "rustup" in it.message })
        assertTrue(result.diagnostics.any { "--emit-only" in it.message })
        assertTrue(File(root, "out/src/lib.rs").isFile, "generated crate survives missing rustc")
        assertTrue(File(root, "out/export-report.json").isFile)
    }

    @Test
    public fun rustcFailureSurfacesStderr() {
        val root = tempDir()
        val engine =
            AotExportEngine(runner = FakeRustc(failCompile = true), env = emptyMap(), osName = "Linux")
        val result =
            engine.export(
                AotExportRequest(
                    sourceName = "main.rot",
                    sourceText = source,
                    crateName = "demo",
                    target = ExportTarget.WINDOWS,
                    outputDir = File(root, "out"),
                    rustcPath = fakeRustcFile(root).path,
                ),
            )
        assertFalse(result.ok)
        assertTrue(result.diagnostics.any { it.code == "E603" && "exit code 1" in it.message })
        assertTrue(result.diagnostics.any { "mismatched types" in it.message })
        assertTrue(
            result.diagnostics.any { it.code == "I602" && "rustup target add" in it.message },
            "cross target hint: ${result.diagnostics}",
        )
    }

    @Test
    public fun unsupportedSourceIsE601() {
        val root = tempDir()
        val engine = AotExportEngine(runner = FakeRustc(), env = emptyMap(), osName = "Linux")
        val result =
            engine.export(
                AotExportRequest(
                    sourceName = "main.rot",
                    sourceText = "fun main() { print(noSuchHostFunction()) }\n",
                    crateName = "demo",
                    outputDir = File(root, "out"),
                    emitOnly = true,
                ),
            )
        assertFalse(result.ok)
        assertTrue(result.diagnostics.any { it.code == "E601" }, "diagnostics: ${result.diagnostics}")
        assertFalse(File(root, "out/src/lib.rs").exists(), "no crate for a rejected program")
    }

    @Test
    public fun crateNameSanitization() {
        assertEquals("my_game", AotExportEngine.crateNameFor("My Game!"))
        assertEquals("ma3d_2d_demo", AotExportEngine.crateNameFor("2d-demo"))
        assertEquals("ma3d_game", AotExportEngine.crateNameFor("!!!"))
        assertTrue(AotExportEngine.isValidCrateName("demo_2"))
        assertFalse(AotExportEngine.isValidCrateName("2demo"))
        assertFalse(AotExportEngine.isValidCrateName("demo-game"))
    }

    @Test
    public fun rustcLocatorSearchOrder() {
        val root = tempDir()
        val binDir = File(root, "bin").apply { mkdirs() }
        val pathRustc =
            File(binDir, "rustc").apply {
                writeText("fake")
                setExecutable(true)
            }
        val explicit =
            File(root, "custom-rustc").apply {
                writeText("fake")
                setExecutable(true)
            }
        val env = mapOf("PATH" to binDir.path)
        assertEquals(pathRustc, RustcLocator.locate(null, env, "Linux", root))
        assertEquals(explicit, RustcLocator.locate(explicit.path, env, "Linux", root))
        assertEquals(
            explicit,
            RustcLocator.locate(null, env + ("RUSTC" to explicit.path), "Linux", root),
        )
        // An explicit-but-missing rustc does not silently fall back to PATH.
        assertEquals(null, RustcLocator.locate(File(root, "missing").path, env, "Linux", root))
        val cargoBin = File(root, ".cargo/bin").apply { mkdirs() }
        val cargoRustc =
            File(cargoBin, "rustc").apply {
                writeText("fake")
                setExecutable(true)
            }
        assertEquals(
            cargoRustc,
            RustcLocator.locate(null, mapOf("PATH" to File(root, "empty").path), "Linux", root),
        )
    }

    @Test
    public fun cliExportScriptEmitOnlyAndJson() {
        val root = tempDir()
        File(root, "game.rot").writeText(source)
        val result =
            Ma3dCli.run(
                listOf("export", "game.rot", "--emit-only", "--output", "dist", "--json"),
                root,
            )
        assertEquals(0, result.exitCode, "lines: ${result.lines}")
        assertTrue("\"ok\":true" in result.lines[0])
        assertTrue("\"crateName\":\"game\"" in result.lines[0])
        assertTrue(File(root, "dist/src/lib.rs").isFile)
        assertTrue(File(root, "dist/include/game.h").isFile)

        val human = Ma3dCli.run(listOf("rot", "export", "game.rot", "--emit-only", "-o", "dist2"), root)
        assertEquals(0, human.exitCode, "lines: ${human.lines}")
        assertTrue(human.lines.any { "emit-only" in it })

        assertEquals(2, Ma3dCli.run(listOf("export", "game.rot", "--target", "amiga"), root).exitCode)
        assertEquals(2, Ma3dCli.run(listOf("export", "game.rot", "--crate-name", "2bad"), root).exitCode)
        assertEquals(2, Ma3dCli.run(listOf("export", "game.rot", "--bogus"), root).exitCode)
        val missingRustc =
            Ma3dCli.run(
                listOf("export", "game.rot", "--rustc", File(root, "nope").path, "-o", "dist3"),
                root,
            )
        assertEquals(1, missingRustc.exitCode)
        assertTrue(missingRustc.lines.any { "E602" in it }, "lines: ${missingRustc.lines}")
        val help = Ma3dCli.run(listOf("help", "export"), root)
        assertEquals(0, help.exitCode)
        assertTrue(help.lines.any { "--emit-only" in it })
    }

    @Test
    public fun cliExportProjectUsesEntryAndMa3dRotProfile() {
        val root = tempDir()
        val created = Ma3dCli.run(listOf("new", "demo", "--template", "empty"), root)
        assertEquals(0, created.exitCode, "lines: ${created.lines}")
        val project = File(root, "demo")
        // The template entry may use stdlib host calls AOT cannot take
        // yet; replace it with an AOT-subset entry to test packaging.
        File(project, "scripts/main.rot").writeText(source)
        val result =
            Ma3dCli.run(
                listOf("export", "demo", "--emit-only", "--profile", "debug", "--json"),
                root,
            )
        assertEquals(0, result.exitCode, "lines: ${result.lines}")
        assertTrue("\"profile\":\"debug\"" in result.lines[0])
        assertTrue(File(project, "build/export").isDirectory)
        val exported = File(project, "build/export").walkTopDown().first { it.name == "lib.rs" }
        assertTrue(exported.readText().contains("ma3d_rot_init"))
    }

    @Test
    public fun systemProcessRunnerCapturesOutput() {
        val root = tempDir()
        val java = File(System.getProperty("java.home"), "bin/java")
        val outcome = SystemProcessRunner.run(listOf(java.path, "-version"), root, 30)
        assertEquals(0, outcome.exitCode)
        assertTrue((outcome.stdout + outcome.stderr).any { "version" in it.lowercase() })
        val missing =
            SystemProcessRunner.run(listOf(File(root, "no-such-binary").path), root, 30)
        assertTrue(missing.launchError != null)
        assertFalse(missing.succeeded)
    }

    @Test
    public fun verifyExportDirectoryAgainstReport() {
        val root = tempDir()
        File(root, "game.rot").writeText(source)
        val exported =
            Ma3dCli.run(listOf("export", "game.rot", "--emit-only", "-o", "dist"), root)
        assertEquals(0, exported.exitCode, "lines: ${exported.lines}")
        val verified = Ma3dCli.run(listOf("export", "--verify", "dist"), root)
        assertEquals(0, verified.exitCode, "lines: ${verified.lines}")
        assertTrue(verified.lines.any { "I603" in it })
        val verifiedJson = Ma3dCli.run(listOf("export", "--verify", "dist", "--json"), root)
        assertEquals(0, verifiedJson.exitCode)
        assertTrue("\"ok\":true" in verifiedJson.lines[0])

        // Tampering with the generated source breaks verification.
        File(root, "dist/src/lib.rs").appendText("// tampered\n")
        val tampered = Ma3dCli.run(listOf("export", "--verify", "dist"), root)
        assertEquals(1, tampered.exitCode)
        assertTrue(tampered.lines.any { "E604" in it && "hash mismatch" in it }, "${tampered.lines}")

        val notExport = Ma3dCli.run(listOf("export", "--verify", "nope"), root)
        assertEquals(1, notExport.exitCode)
        assertTrue(notExport.lines.any { "E605" in it })
        assertEquals(
            2,
            Ma3dCli.run(listOf("export", "game.rot", "--verify", "dist"), root).exitCode,
        )
    }
}
