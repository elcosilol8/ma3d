package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.aot.AotEntry
import dev.ma3d.rotlang.aot.AotOptions
import dev.ma3d.rotlang.aot.AotResult
import dev.ma3d.rotlang.aot.RotlangAot
import dev.ma3d.rotlang.vm.CompileOptions
import dev.ma3d.rotlang.vm.LoadResult
import dev.ma3d.rotlang.vm.ScriptModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Source-level std modules (std/result, std/seq, std/async) on the VM
 * and through linked AOT generation.
 */
class StdModulesTest {
    private fun load(source: String): ScriptModule {
        val module =
            ScriptModule(
                HostRegistry(),
                compileOptions =
                    CompileOptions(moduleSource = RotlangStdModules.moduleSource()),
            )
        val result = module.load(source)
        if (result !is LoadResult.Ok) fail("load failed: $result\nsource:\n$source")
        module.coroutines?.runUntilIdle()
        return module
    }

    @Test
    fun `std result combinators chain typed results`() {
        val module =
            load(
                """
                import { ok, err, mapResult, andThen, valueOr, catching, collectResults } from "std/result"
                val chained = andThen(mapResult(ok(20)) { it + 1 }) { ok(it * 2) }
                print(valueOr(chained, -1))
                print(valueOr(err("nope"), -1))
                print(catching { throw "boom" }.error)
                print(collectResults([ok(1), ok(2), ok(3)]).value)
                print(collectResults([ok(1), err("bad")]).error)
                """.trimIndent(),
            )
        assertEquals(listOf("42", "-1", "boom", "[1, 2, 3]", "bad"), module.output)
    }

    @Test
    fun `std seq combinators fold window and group`() {
        val module =
            load(
                """
                import { fold, windows, chunked, groupBy, partition, distinctBy } from "std/seq"
                print(fold([1, 2, 3, 4], 0) { acc, n -> acc + n })
                print(windows([1, 2, 3, 4], 3))
                print(chunked([1, 2, 3, 4, 5], 2))
                print(groupBy(["ant", "ape", "bat"]) { len(it) })
                val split = partition([1, 2, 3, 4]) { it % 2 == 0 }
                print(split.matching)
                print(split.rest)
                print(distinctBy([1, 2, 3, 4]) { it % 2 })
                """.trimIndent(),
            )
        assertEquals(
            listOf(
                "10",
                "[[1, 2, 3], [2, 3, 4]]",
                "[[1, 2], [3, 4], [5]]",
                "{3: [ant, ape, bat]}",
                "[2, 4]",
                "[1, 3]",
                "[1, 2]",
            ),
            module.output,
        )
    }

    @Test
    fun `std async helpers retry timeout and channels`() {
        val module =
            load(
                """
                import { retryTimes, timeoutResult, sendAll, receiveAll } from "std/async"
                suspend fun run() {
                    var attempts = 0
                    val retried = retryTimes(3, 1, suspend {
                        attempts += 1
                        if (attempts < 3) { throw "again" }
                        attempts
                    })
                    print(retried.value)
                    val timedOut = timeoutResult(2, suspend {
                        delayTicks(5)
                        99
                    })
                    print(timedOut.error.kind)
                    val ch = channel(2)
                    launch { sendAll(ch, [10, 20, 30]) }
                    print(receiveAll(ch))
                }
                launch { run() }
                """.trimIndent(),
            )
        assertEquals(listOf("3", "Timeout", "[10, 20, 30]"), module.output)
    }

    @Test
    fun `std modules aot generate through linked export`() {
        val source =
            """
            import { ok, mapResult, valueOr } from "std/result"
            import { fold } from "std/seq"
            print(valueOr(mapResult(ok(41)) { it + 1 }, -1))
            print(fold([1, 2, 3], 0) { acc, n -> acc + n })
            """.trimIndent()
        val generated =
            RotlangAot.generateLinked(
                source,
                RotlangStdModules.moduleSource(),
                AotOptions(entry = AotEntry.INITIALIZER_ONLY),
            )
        assertTrue(generated is AotResult.Ok, "$generated")
        val output = (generated as AotResult.Ok).output
        assertEquals(
            listOf("std/result", "std/seq"),
            output.linkedModules.map { it.name }.sorted(),
        )
    }

    @Test
    fun `catalog covers every exported std function`() {
        val catalog = RotlangStdModules.catalog()
        for ((module, source) in RotlangStdModules.sources) {
            val exported =
                Regex("""export (?:suspend )?fun (\w+)""")
                    .findAll(source)
                    .map { it.groupValues[1] }
                    .toSet()
            val documented =
                catalog.filter { it.category == module }.map { it.name }.toSet()
            assertEquals(exported, documented, "catalog drift for $module")
        }
    }

    @Test
    fun `std async aot generates the scheduler`() {
        val source =
            """
            import { afterTicks } from "std/async"
            suspend fun run() {
                print(afterTicks(2, suspend { 42 }))
            }
            launch { run() }
            """.trimIndent()
        val generated =
            RotlangAot.generateLinked(
                source,
                RotlangStdModules.moduleSource(),
                AotOptions(entry = AotEntry.INITIALIZER_ONLY),
            )
        assertTrue(generated is AotResult.Ok, "$generated")
        assertTrue((generated as AotResult.Ok).output.usesCoroutines)
    }
}
