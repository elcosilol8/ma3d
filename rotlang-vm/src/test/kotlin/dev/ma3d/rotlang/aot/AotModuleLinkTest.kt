package dev.ma3d.rotlang.aot

import dev.ma3d.rotlang.vm.InMemoryModuleSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * AOT import/module linking: the linker merges the graph before
 * codegen, so multi-file games (including suspend modules) export as
 * one self-contained Rust file.
 */
class AotModuleLinkTest {
    private fun generateLinked(
        source: String,
        modules: Map<String, String>,
        options: AotOptions = AotOptions(),
    ): AotOutput =
        when (val result = RotlangAot.generateLinked(source, InMemoryModuleSource(modules), options)) {
            is AotResult.Ok -> result.output
            is AotResult.Failed -> fail("linked AOT generation failed: ${result.diagnostics}")
        }

    @Test
    fun `imports merge into one rust file with mangled names`() {
        val output =
            generateLinked(
                """
                import { double, factor } from "mathx"
                import "greeter" as g
                print(double(factor))
                print(g.greet())
                """.trimIndent(),
                mapOf(
                    "mathx" to
                        """
                        export fun double(x: Int): Int { return x * 2 }
                        export val factor = 21
                        """.trimIndent(),
                    "greeter" to
                        """
                        import { double } from "mathx"
                        export fun greet(): String { return "value " + str(double(21)) }
                        """.trimIndent(),
                ),
            )
        assertEquals(listOf("greeter", "mathx"), output.linkedModules.map { it.name }.sorted())
        assertTrue(output.rustSource.contains("mathx::double"), "mangled function name")
        assertTrue(output.functions.any { it.contains("double") }, "${output.functions}")
    }

    @Test
    fun `suspend modules link and emit the scheduler`() {
        val output =
            generateLinked(
                """
                import { patrol } from "ai/patrol"
                launch { patrol(1) }
                """.trimIndent(),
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
        assertTrue(output.usesCoroutines)
        assertTrue(output.rustSource.contains("rot_sched_advance"))
        assertEquals(listOf("ai/patrol"), output.linkedModules.map { it.name })
    }

    @Test
    fun `unknown module is a diagnostic not a partial export`() {
        val result =
            RotlangAot.generateLinked(
                "import \"nope\"\nprint(1)",
                InMemoryModuleSource(emptyMap()),
            )
        assertTrue(result is AotResult.Failed, "$result")
        assertTrue(
            (result as AotResult.Failed).diagnostics.any { it.message.contains("nope") },
            "${result.diagnostics}",
        )
    }

    @Test
    fun `import cycles are diagnostics`() {
        val result =
            RotlangAot.generateLinked(
                "import \"a\"\nprint(1)",
                InMemoryModuleSource(
                    mapOf(
                        "a" to "import \"b\"\nexport fun fa(): Int { return 1 }",
                        "b" to "import \"a\"\nexport fun fb(): Int { return 2 }",
                    ),
                ),
            )
        assertTrue(result is AotResult.Failed, "$result")
    }

    @Test
    fun `unlinked import through plain generate points at generateLinked`() {
        val result = RotlangAot.generate("import \"other\"\nprint(1)")
        assertTrue(result is AotResult.Failed, "$result")
        assertTrue(
            (result as AotResult.Failed).diagnostics.any {
                it.message.contains("generateLinked")
            },
            "${result.diagnostics}",
        )
    }

    @Test
    fun `linked generation is deterministic`() {
        val modules =
            mapOf(
                "mathx" to "export fun double(x: Int): Int { return x * 2 }",
            )
        val source = "import { double } from \"mathx\"\nprint(double(21))"
        val first = generateLinked(source, modules).rustSource
        val second = generateLinked(source, modules).rustSource
        assertEquals(first, second)
    }
}
