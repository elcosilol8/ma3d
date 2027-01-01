package dev.ma3d.rotlang.aot

import dev.ma3d.rotlang.HostParameter
import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.HostSignature
import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.RotValues
import dev.ma3d.rotlang.vm.LoadResult
import dev.ma3d.rotlang.vm.ScriptModule
import dev.ma3d.rotlang.vm.VmResult
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * End-to-end AOT loader verification (wave 6): `.rot` source -> Rust
 * (AOT backend) -> `rustc --crate-type cdylib` -> `.so`/`.dll`/`.dylib`
 * -> Kotlin [AotNativeLibrary] (`System.load` + JNI shim) ->
 * `ma3d_rot_init` / `ma3d_rot_call_main`, with the native result
 * checked against the VM running the same program.
 *
 * One library per JVM process (JNI binding is per class), so the
 * success, script-error and re-init paths share one program whose
 * `main` throws on its second call. Skips honestly without rustc;
 * CI build jobs install the Rust toolchain and run this for real.
 */
class AotNativeLibraryTest {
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
                    val process = ProcessBuilder(candidate, "--version").redirectErrorStream(true).start()
                    process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0
                }.getOrDefault(false)
            if (found) return Path.of(candidate)
        }
        return null
    }

    /** Mock engine hosts (input/ECS/audio) shared by VM and native runs. */
    private class MockHosts {
        val calls = mutableListOf<String>()
        private var nextEntity = 100

        fun registry(): HostRegistry {
            val registry = HostRegistry()
            registry.register(
                HostSignature("inputAxis", listOf(HostParameter("name", "String")), "Float"),
            ) { args ->
                calls += "inputAxis(${(args[0] as RotValue.StringValue).value})"
                RotValue.FloatValue(0.5)
            }
            registry.register(
                HostSignature("ecsSpawn", listOf(HostParameter("kind", "String")), "Int"),
            ) { args ->
                calls += "ecsSpawn(${(args[0] as RotValue.StringValue).value})"
                RotValue.IntValue((nextEntity++).toLong())
            }
            registry.register(
                HostSignature("audioPlay", listOf(HostParameter("entity", "Int")), "Bool"),
            ) { args ->
                calls += "audioPlay(${(args[0] as RotValue.IntValue).value})"
                RotValue.BoolValue(true)
            }
            return registry
        }
    }

    private fun vmMainRendered(
        source: String,
        registry: HostRegistry = HostRegistry(),
    ): String {
        val module = ScriptModule(registry)
        val load = module.load(source)
        if (load !is LoadResult.Ok) fail("VM load failed: $load")
        return when (val result = module.call("main")) {
            is VmResult.Ok -> RotValues.render(result.value)
            is VmResult.Err -> fail("VM main failed: ${result.error.message}")
        }
    }

    @Test fun `missing library is a typed failure`() {
        val result = AotNativeLibrary.load("/nonexistent/libma3d_rot_aot.so")
        assertTrue(result is AotLoadResult.Failed, "expected typed failure, got $result")
    }

    @Test fun `rot to cdylib to kotlin loader matches vm`() {
        val rustc = rustc()
        assumeTrue(rustc != null, "no Rust toolchain (rustc) available; AOT loader test skipped")
        val source =
            """
            var calls = 0
            fun fib(n: Int): Int {
                if n < 2 { return n }
                return fib(n - 1) + fib(n - 2)
            }
            fun main(): Int {
                calls = calls + 1
                if calls > 1 { throw "second call" }
                val axis = inputAxis("move_x")
                val entity = ecsSpawn("ember")
                val played = audioPlay(entity)
                if !played { throw "audio failed" }
                return fib(15) + entity + floor(axis * 10.0)
            }
            """.trimIndent()
        val generated =
            when (
                    val result =
                        RotlangAot.generate(
                            source,
                            AotOptions(hostFunctions = MockHosts().registry().signatures()),
                        )
                ) {
                is AotResult.Ok -> result.output
                is AotResult.Failed -> fail("AOT generation failed: ${result.diagnostics}")
            }
        assertTrue(generated.rustSource.contains("Java_dev_ma3d_rotlang_aot_AotNativeLibrary_nativeCallMain"))
        assertTrue(generated.rustSource.contains("Java_dev_ma3d_platformandroid_AotNativeLibrary_nativeCallMain"))

        val dir = Files.createTempDirectory("ma3d-aot-loader-")
        val sourceFile = dir.resolve("generated.rs")
        val os = System.getProperty("os.name").lowercase()
        val libraryName =
            when {
                os.contains("win") -> "ma3d_rot_aot.dll"
                os.contains("mac") -> "libma3d_rot_aot.dylib"
                else -> "libma3d_rot_aot.so"
            }
        val library = dir.resolve(libraryName)
        Files.writeString(sourceFile, generated.rustSource)
        val compile =
            ProcessBuilder(
                rustc!!.toString(),
                "--edition=2021",
                "-O",
                "--crate-type",
                "cdylib",
                "-o",
                library.toString(),
                sourceFile.toString(),
            ).redirectErrorStream(true).start()
        val compileOutput = compile.inputStream.readBytes().decodeToString()
        assertTrue(compile.waitFor(300, TimeUnit.SECONDS), "rustc cdylib timed out")
        assertEquals(0, compile.exitValue(), "rustc cdylib failed:\n$compileOutput")
        assertTrue(Files.size(library) > 0, "cdylib is empty")

        val loaded =
            when (val result = AotNativeLibrary.load(library.toString())) {
                is AotLoadResult.Ok -> result.library
                is AotLoadResult.Failed -> fail("loader failed: ${result.reason}")
            }
        assertEquals(AotFfi.abiVersion, loaded.abiVersion)
        val nativeHosts = MockHosts()
        val nativeRegistry = nativeHosts.registry()
        assertTrue(loaded.registerHost(nativeRegistry), "native host registration failed")
        assertEquals(AotCallResult.Ok(""), loaded.init())

        val nativeMain = loaded.callMain()
        val vmHosts = MockHosts()
        assertEquals(AotCallResult.Ok(vmMainRendered(source, vmHosts.registry())), nativeMain)
        assertEquals(AotCallResult.Ok("715"), nativeMain)
        assertEquals(
            listOf("inputAxis(move_x)", "ecsSpawn(ember)", "audioPlay(100)"),
            nativeHosts.calls,
        )
        assertEquals(vmHosts.calls, nativeHosts.calls)

        val second = loaded.callMain()
        assertTrue(second is AotCallResult.Failed, "second call must fail typed, got $second")
        assertEquals(AotNativeLibrary.STATUS_SCRIPT_ERROR, (second as AotCallResult.Failed).status)
        assertTrue(second.error.contains("second call"), "error text: ${second.error}")
        assertTrue(loaded.lastError().contains("second call"))

        // Re-init resets globals; main succeeds again (host state continues).
        assertEquals(AotCallResult.Ok(""), loaded.init())
        assertEquals(AotCallResult.Ok("716"), loaded.callMain())
    }
}
