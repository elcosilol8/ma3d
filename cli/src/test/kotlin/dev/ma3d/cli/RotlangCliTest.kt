package dev.ma3d.cli

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class RotlangCliTest {
    private fun tempDir(): File = Files.createTempDirectory("ma3d-rot-cli-test").toFile()

    private fun writeScript(
        root: File,
        name: String,
        source: String,
    ): File {
        val file = File(root, name)
        file.parentFile.mkdirs()
        file.writeText(source)
        return file
    }

    @Test
    public fun rotRunExecutesMainWithStdlib() {
        val root = tempDir()
        writeScript(
            root,
            "main.rot",
            """
            fn main() {
                print("hello")
                print(clamp(15, 0, 10))
                print(map([1, 2, 3], fn(x) => x * x))
            }
            """.trimIndent(),
        )
        val result = Ma3dCli.run(listOf("rot", "run", "main.rot"), root)
        assertEquals(0, result.exitCode, "lines: ${result.lines}")
        assertEquals(listOf("hello", "10.0", "[1, 4, 9]"), result.lines)
    }

    @Test
    public fun rotRunNamedFunctionAndErrors() {
        val root = tempDir()
        writeScript(root, "lib.rot", "fn answer() { return 42 }\n")
        val result = Ma3dCli.run(listOf("rot", "run", "lib.rot", "answer"), root)
        assertEquals(0, result.exitCode)
        assertEquals(listOf("= 42"), result.lines)
        writeScript(root, "bad.rot", "fn main() { let x: Int = \"text\" }\n")
        val failed = Ma3dCli.run(listOf("rot", "run", "bad.rot"), root)
        assertEquals(1, failed.exitCode)
        assertTrue(failed.lines.any { it.startsWith("error:") })
        assertEquals(2, Ma3dCli.run(listOf("rot", "run", "missing.rot"), root).exitCode)
    }

    @Test
    public fun rotRunResolvesImports() {
        val root = tempDir()
        writeScript(root, "mathx.rot", "export fn double(x) { return x * 2 }\n")
        writeScript(
            root,
            "main.rot",
            "import { double } from \"mathx\"\nfn main() { print(double(21)) }\n",
        )
        val result = Ma3dCli.run(listOf("rot", "run", "main.rot"), root)
        assertEquals(0, result.exitCode, "lines: ${result.lines}")
        assertEquals(listOf("42"), result.lines)
    }

    @Test
    public fun rotCheckFmtDisasmTranspile() {
        val root = tempDir()
        writeScript(root, "main.rot", "fn   main( ){print(1+2)}\n")
        val check = Ma3dCli.run(listOf("rot", "check", "main.rot"), root)
        assertEquals(0, check.exitCode, "lines: ${check.lines}")
        assertTrue(check.lines.any { it.startsWith("ok:") })
        val formatted = Ma3dCli.run(listOf("rot", "fmt", "main.rot"), root)
        assertEquals(0, formatted.exitCode)
        assertTrue(formatted.lines.any { "fun main()" in it }, "lines: ${formatted.lines}")
        val written = Ma3dCli.run(listOf("rot", "fmt", "main.rot", "--write"), root)
        assertEquals(0, written.exitCode)
        assertTrue(File(root, "main.rot").readText().contains("fun main()"))
        val disasm = Ma3dCli.run(listOf("rot", "disasm", "main.rot"), root)
        assertEquals(0, disasm.exitCode)
        assertTrue(disasm.lines.isNotEmpty())
        val transpiled = Ma3dCli.run(listOf("rot", "transpile", "main.rot"), root)
        assertEquals(0, transpiled.exitCode)
        assertTrue(transpiled.lines.any { "object MainScript" in it })
    }

    @Test
    public fun rotTestCommand() {
        val root = tempDir()
        writeScript(
            root,
            "main_test.rot",
            """
            fn testOk() { assertEqual(4, 2 + 2) }
            fn testAlsoOk() { assertTrue(3 > 1) }
            """.trimIndent(),
        )
        val result = Ma3dCli.run(listOf("rot", "test", "main_test.rot"), root)
        assertEquals(0, result.exitCode, "lines: ${result.lines}")
        assertTrue(result.lines.any { it.contains("2 passed") })
        writeScript(root, "fail_test.rot", "fn testBad() { assertTrue(false) }\n")
        assertEquals(1, Ma3dCli.run(listOf("rot", "test", "fail_test.rot"), root).exitCode)
    }

    @Test
    public fun rotExamplesDocsRepl() {
        val root = tempDir()
        val examples = Ma3dCli.run(listOf("rot", "examples"), root)
        assertEquals(0, examples.exitCode)
        assertTrue(examples.lines.size > 10)
        val first = examples.lines.first().substringBefore(" ")
        val run = Ma3dCli.run(listOf("rot", "examples", first), root)
        assertEquals(0, run.exitCode, "example $first lines: ${run.lines}")
        assertEquals(2, Ma3dCli.run(listOf("rot", "examples", "nope"), root).exitCode)
        val docs = Ma3dCli.run(listOf("rot", "docs", "clamp"), root)
        assertEquals(0, docs.exitCode)
        assertTrue(docs.lines.any { "clamp" in it })
        val repl =
            Ma3dCli.run(
                listOf("rot", "repl"),
                root,
                stdin = listOf("let x = 40", "x + 2", ":quit", "x"),
            )
        assertEquals(0, repl.exitCode)
        assertEquals(listOf("42", "Bye."), repl.lines)
    }

    @Test
    public fun rotPkgCheckAndResolve() {
        val root = tempDir()
        writeScript(
            root,
            "rot.toml",
            """
            [package]
            name = "game"
            version = "0.1.0"
            [dependencies]
            lib = "^1.0.0"
            """.trimIndent(),
        )
        val check = Ma3dCli.run(listOf("rot", "pkg", "check", "rot.toml"), root)
        assertEquals(0, check.exitCode, "lines: ${check.lines}")
        assertTrue(check.lines.any { "game 0.1.0" in it })
        writeScript(
            root,
            "registry/lib-1.2.0.toml",
            "[package]\nname = \"lib\"\nversion = \"1.2.0\"\n",
        )
        writeScript(root, "registry/lib-1.2.0.rot", "export fn value() { return 2 }\n")
        val resolved =
            Ma3dCli.run(
                listOf("rot", "pkg", "resolve", "rot.toml", "registry"),
                root,
            )
        assertEquals(0, resolved.exitCode, "lines: ${resolved.lines}")
        assertTrue(resolved.lines.any { "lib" in it && "1.2.0" in it })
        writeScript(root, "bad.toml", "nonsense")
        assertEquals(1, Ma3dCli.run(listOf("rot", "pkg", "check", "bad.toml"), root).exitCode)
    }

    @Test
    public fun projectCheckCompilesScriptsAndCookIncludesThem() {
        val root = tempDir()
        assertEquals(0, Ma3dCli.run(listOf("new", "demo"), root).exitCode)
        val project = File(root, "demo")
        assertTrue(File(project, "rot.toml").isFile)
        assertTrue(File(project, "tests/main_test.rot").isFile)
        assertEquals(0, Ma3dCli.run(listOf("check", "demo"), root).exitCode)
        assertEquals(0, Ma3dCli.run(listOf("cook", "demo"), root).exitCode)
        val manifest = File(project, "cooked/manifest.txt").readText()
        assertTrue(manifest.contains("scripts=1"), manifest)
        assertTrue(manifest.contains("script main.rot"), manifest)
        File(project, "scripts/broken.rot").writeText("fn main() { let x: Int = \"s\" }\n")
        val failed = Ma3dCli.run(listOf("check", "demo"), root)
        assertEquals(1, failed.exitCode)
        assertTrue(failed.lines.any { "broken.rot" in it }, "lines: ${failed.lines}")
    }
}
