package dev.ma3d.rotlang.aot

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.vm.LoadResult
import dev.ma3d.rotlang.vm.ScriptModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

class AotCodegenTest {
    private fun generate(
        source: String,
        options: AotOptions = AotOptions(),
    ): AotOutput =
        when (val result = RotlangAot.generate(source, options)) {
            is AotResult.Ok -> result.output
            is AotResult.Failed -> fail("AOT generation failed: ${result.diagnostics}")
        }

    private fun diagnostics(source: String): List<AotDiagnostic> =
        when (val result = RotlangAot.generate(source)) {
            is AotResult.Ok -> fail("Expected AOT failure, got success")
            is AotResult.Failed -> result.diagnostics
        }

    @Test fun `generates self-contained rust with runtime and ffi`() {
        val output = generate("fun main(): Int { return 40 + 2 }")
        assertTrue(output.rustSource.contains("pub enum Value"), "runtime value enum")
        assertTrue(output.rustSource.contains("fn rot_fn_main_0"), "generated main")
        assertTrue(output.rustSource.contains("ma3d_rot_init"), "ffi init")
        assertTrue(output.rustSource.contains("ma3d_rot_call_main"), "ffi call main")
        assertTrue(output.rustSource.contains("fn main()"), "binary entry")
        assertEquals(listOf("main"), output.functions)
        assertTrue(output.cargoToml!!.contains("crate-type = [\"cdylib\", \"staticlib\", \"rlib\"]"))
        assertTrue(output.cHeader!!.contains("ma3d_rot_abi_version"))
    }

    @Test fun `generation is deterministic`() {
        for ((name, source) in AotPrograms.all) {
            val first = generate(source).rustSource
            val second = generate(source).rustSource
            assertEquals(first, second, "program $name must generate byte-identical Rust")
        }
    }

    @Test fun `all conformance programs generate and run on the vm`() {
        for ((name, source) in AotPrograms.all) {
            val output = generate(source, AotOptions(entry = AotEntry.INITIALIZER_ONLY))
            assertTrue(output.rustSource.contains("pub fn rot_init()"), name)
            val module = ScriptModule(HostRegistry())
            val load = module.load(source)
            assertTrue(load is LoadResult.Ok, "VM load failed for $name: $load")
            assertTrue(module.output.isNotEmpty(), "VM output empty for $name")
        }
    }

    @Test fun `library entry emits no binary main`() {
        val output = generate("fun main(): Int { return 1 }", AotOptions(entry = AotEntry.LIBRARY))
        assertTrue(!output.rustSource.contains("\nfn main()"), "library mode must not emit fn main")
        assertTrue(output.rustSource.contains("pub fn rot_entry_main()"))
    }

    @Test fun `captured locals are boxed and globals are thread local`() {
        val output =
            generate(
                """
                var total = 0
                fun make() {
                    var count = 0
                    return { count = count + 1
                        count }
                }
                print(make()())
                """.trimIndent(),
            )
        assertTrue(output.rustSource.contains("thread_local!"), "globals are thread_local")
        assertTrue(output.rustSource.contains(": Cell = rot_cell("), "captured local boxed")
        assertEquals(listOf("total"), output.globals)
    }

    @Test fun `unsupported constructs are diagnostics not silent miscompiles`() {
        val cases =
            listOf(
                "import \"other\"\nprint(1)" to "import",
                "print(hostCall(1))" to "hostCall",
            )
        for ((source, needle) in cases) {
            val found = diagnostics(source)
            assertTrue(
                found.any { it.message.contains(needle, ignoreCase = true) },
                "expected diagnostic mentioning $needle, got $found",
            )
        }
    }

    @Test fun `suspend and coroutine intrinsics generate a scheduler`() {
        val output =
            generate(
                """
                suspend fun work() { delayTicks(1) }
                fun main() { launch { work() } }
                """.trimIndent(),
            )
        assertTrue(output.usesCoroutines)
        assertTrue(output.rustSource.contains("rot_sched_advance"), "scheduler runtime")
        assertTrue(output.rustSource.contains("ma3d_rot_advance"), "scheduler ffi")
        assertTrue(output.cHeader!!.contains("ma3d_rot_advance"), "scheduler header")
        val plain = generate("fun main(): Int { return 1 }")
        assertTrue(!plain.usesCoroutines)
        assertTrue(!plain.rustSource.contains("rot_sched_advance"), "no scheduler without coroutines")
    }

    @Test fun `checker errors are reported before generation`() {
        val found = diagnostics("fun main(): Int { return \"text\" }")
        assertTrue(found.isNotEmpty())
    }

    @Test fun `string escaping survives generation`() {
        val output = generate("""print("quote \" backslash \\ newline \n tab \t")""")
        assertTrue(output.rustSource.contains("\\\""), "escaped quote in Rust literal")
        assertTrue(output.rustSource.contains("\\\\"), "escaped backslash in Rust literal")
        assertTrue(output.rustSource.contains("\\n"), "escaped newline in Rust literal")
    }

    @Test fun `supported builtins include json and regex`() {
        assertTrue("map" in RotlangAot.supportedBuiltins)
        assertTrue("print" in RotlangAot.supportedBuiltins)
        assertTrue("jsonParse" in RotlangAot.supportedBuiltins)
        assertTrue("jsonStringify" in RotlangAot.supportedBuiltins)
        assertTrue("regexMatch" in RotlangAot.supportedBuiltins)
        assertTrue("regexFind" in RotlangAot.supportedBuiltins)
        assertTrue("regexReplace" in RotlangAot.supportedBuiltins)
        assertTrue(RotlangAot.supportedBuiltins.size >= 100)
    }

    @Test fun `data class desugaring generates with a warning`() {
        val output =
            generate(
                """
                data class Player(val name: String, var hp: Int)
                val ada = Player("Ada", 30)
                print(ada.name)
                print(ada.copy(hp = 12).hp)
                """.trimIndent(),
            )
        assertTrue(output.warnings.any { it.contains("Player") }, "warnings: ${output.warnings}")
        assertTrue(output.rustSource.contains("rot_fn___rot_copy"), "copy dispatcher generated")
    }
}
