package dev.ma3d.rotlang.aot

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.vm.CompileOptions
import dev.ma3d.rotlang.vm.InMemoryModuleSource
import dev.ma3d.rotlang.vm.LoadResult
import dev.ma3d.rotlang.vm.ScriptModule
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * End-to-end AOT verification: generate Rust, compile it with the system
 * `rustc`, run the native binary, and compare its stdout with the VM's
 * initializer output for the same program.
 *
 * When no Rust toolchain is installed the tests skip honestly via JUnit
 * assumptions (visible as skipped, never silently green); CI runners with
 * rustc/cargo execute them for real. Set `MA3D_RUSTC` to point at a
 * specific rustc binary.
 */
class AotRustExecutionTest {
    private fun rustc(): Path? {
        val candidates =
            listOfNotNull(
                System.getenv("MA3D_RUSTC"),
                "rustc",
                System.getProperty("user.home") + "/.cargo/bin/rustc",
                System.getenv("HOME")?.plus("/.cargo/bin/rustc"),
            )
        for (candidate in candidates) {
            val found =
                runCatching {
                    val process =
                        ProcessBuilder(candidate, "--version")
                            .redirectErrorStream(true)
                            .start()
                    val finished = process.waitFor(30, TimeUnit.SECONDS)
                    finished && process.exitValue() == 0
                }.getOrDefault(false)
            if (found) return Path.of(candidate)
        }
        return null
    }

    private fun vmOutput(source: String): List<String> {
        val module = ScriptModule(HostRegistry())
        val load = module.load(source)
        if (load !is LoadResult.Ok) fail("VM load failed: $load")
        module.coroutines?.runUntilIdle()
        return module.output
    }

    private fun compileAndRun(
        rustc: Path,
        name: String,
        rustSource: String,
    ): List<String> {
        val dir = Files.createTempDirectory("ma3d-aot-$name-")
        try {
            val sourceFile = dir.resolve("generated.rs")
            val binary = dir.resolve(if (isWindows()) "generated.exe" else "generated")
            Files.writeString(sourceFile, rustSource)
            val compile =
                ProcessBuilder(
                    rustc.toString(),
                    "--edition=2021",
                    "-O",
                    "-o",
                    binary.toString(),
                    sourceFile.toString(),
                ).redirectErrorStream(true).start()
            val compileOutput = compile.inputStream.readBytes().decodeToString()
            assertTrue(compile.waitFor(300, TimeUnit.SECONDS), "rustc timed out for $name")
            assertEquals(0, compile.exitValue(), "rustc failed for $name:\n$compileOutput")

            val run = ProcessBuilder(binary.toString()).redirectErrorStream(false).start()
            val stdout = run.inputStream.readBytes().decodeToString()
            val stderr = run.errorStream.readBytes().decodeToString()
            assertTrue(run.waitFor(60, TimeUnit.SECONDS), "binary timed out for $name")
            assertEquals(0, run.exitValue(), "binary failed for $name: $stderr")
            val trimmed = stdout.removeSuffix("\n").removeSuffix("\r")
            return if (trimmed.isEmpty()) emptyList() else trimmed.lines()
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private fun isWindows(): Boolean = System.getProperty("os.name").lowercase().contains("win")

    @Test fun `native binaries match vm output for conformance programs`() {
        val rustc = rustc()
        assumeTrue(rustc != null, "no Rust toolchain (rustc) available; AOT execution test skipped")
        for ((name, source) in AotPrograms.all) {
            val generated =
                when (val result = RotlangAot.generate(source, AotOptions(entry = AotEntry.INITIALIZER_ONLY))) {
                    is AotResult.Ok -> result.output
                    is AotResult.Failed -> fail("AOT generation failed for $name: ${result.diagnostics}")
                }
            val nativeOutput = compileAndRun(rustc!!, name, generated.rustSource)
            assertEquals(vmOutput(source), nativeOutput, "output mismatch for $name")
        }
    }

    @Test fun `native coroutine binaries match vm scheduler output`() {
        val rustc = rustc()
        assumeTrue(rustc != null, "no Rust toolchain (rustc) available; AOT execution test skipped")
        for ((name, source) in AotPrograms.coroutinePrograms) {
            val generated =
                when (val result = RotlangAot.generate(source, AotOptions(entry = AotEntry.INITIALIZER_ONLY))) {
                    is AotResult.Ok -> result.output
                    is AotResult.Failed -> fail("AOT generation failed for $name: ${result.diagnostics}")
                }
            val nativeOutput = compileAndRun(rustc!!, name, generated.rustSource)
            assertEquals(vmOutput(source), nativeOutput, "output mismatch for $name")
        }
    }

    @Test fun `linked suspend modules execute natively like the vm`() {
        val rustc = rustc()
        assumeTrue(rustc != null, "no Rust toolchain (rustc) available; AOT execution test skipped")
        val modules =
            InMemoryModuleSource(
                mapOf(
                    "ai/patrol" to
                        """
                        export suspend fun patrol(id: Int) {
                            print("start" + str(id))
                            delayTicks(2)
                            print("end" + str(id))
                        }
                        """.trimIndent(),
                ),
            )
        val source =
            """
            import { patrol } from "ai/patrol"
            launch { patrol(1) }
            launch { patrol(2) }
            """.trimIndent()
        val generated =
            when (
                val result =
                    RotlangAot.generateLinked(
                        source,
                        modules,
                        AotOptions(entry = AotEntry.INITIALIZER_ONLY),
                    )
            ) {
                is AotResult.Ok -> result.output
                is AotResult.Failed -> fail("linked AOT generation failed: ${result.diagnostics}")
            }
        val nativeOutput = compileAndRun(rustc!!, "linked-patrol", generated.rustSource)
        val module =
            ScriptModule(
                HostRegistry(),
                compileOptions = CompileOptions(moduleSource = modules),
            )
        val load = module.load(source)
        if (load !is LoadResult.Ok) fail("VM load failed: $load")
        module.coroutines?.runUntilIdle()
        assertEquals(module.output, nativeOutput)
    }

    @Test fun `initializer and main entry prints main result`() {
        val rustc = rustc()
        assumeTrue(rustc != null, "no Rust toolchain (rustc) available; AOT execution test skipped")
        val source =
            """
            fun fib(n: Int): Int {
                if n < 2 { return n }
                return fib(n - 1) + fib(n - 2)
            }
            fun main(): Int { return fib(15) }
            """.trimIndent()
        val generated =
            when (val result = RotlangAot.generate(source)) {
                is AotResult.Ok -> result.output
                is AotResult.Failed -> fail("AOT generation failed: ${result.diagnostics}")
            }
        assertEquals(listOf("610"), compileAndRun(rustc!!, "main-entry", generated.rustSource))
    }

    @Test fun `uncaught throw exits nonzero with message on stderr`() {
        val rustc = rustc()
        assumeTrue(rustc != null, "no Rust toolchain (rustc) available; AOT execution test skipped")
        val generated =
            when (val result = RotlangAot.generate("throw \"boom\"")) {
                is AotResult.Ok -> result.output
                is AotResult.Failed -> fail("AOT generation failed: ${result.diagnostics}")
            }
        val dir = Files.createTempDirectory("ma3d-aot-throw-")
        try {
            val sourceFile = dir.resolve("generated.rs")
            val binary = dir.resolve(if (isWindows()) "generated.exe" else "generated")
            Files.writeString(sourceFile, generated.rustSource)
            val compile =
                ProcessBuilder(rustc!!.toString(), "--edition=2021", "-O", "-o", binary.toString(), sourceFile.toString())
                    .redirectErrorStream(true)
                    .start()
            val compileOutput = compile.inputStream.readBytes().decodeToString()
            assertTrue(compile.waitFor(300, TimeUnit.SECONDS))
            assertEquals(0, compile.exitValue(), "rustc failed:\n$compileOutput")
            val run = ProcessBuilder(binary.toString()).redirectErrorStream(true).start()
            val output = run.inputStream.readBytes().decodeToString()
            assertTrue(run.waitFor(60, TimeUnit.SECONDS))
            assertTrue(run.exitValue() != 0, "uncaught throw must exit nonzero")
            assertTrue(output.contains("boom"), "stderr should carry the thrown value: $output")
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
