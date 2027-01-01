package dev.ma3d.rotlang.aot

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * AOT suspend lowering: state machines plus the Rust scheduler port.
 * Execution conformance lives in [AotPrograms.coroutinePrograms] and
 * the rustc execution test; here generation shape and diagnostics.
 */
class AotSuspendTest {
    private fun generate(
        source: String,
        options: AotOptions = AotOptions(),
    ): AotOutput =
        when (val result = RotlangAot.generate(source, options)) {
            is AotResult.Ok -> result.output
            is AotResult.Failed -> fail("AOT generation failed: ${result.diagnostics}")
        }

    @Test
    fun `suspend function lowers to frame and step state machine`() {
        val output =
            generate(
                """
                suspend fun patrol(id: Int) {
                    print(id)
                    delayTicks(2)
                    print(id)
                }
                launch { patrol(1) }
                """.trimIndent(),
            )
        assertTrue(output.usesCoroutines)
        assertTrue(output.rustSource.contains("_frame"), "frame factory")
        assertTrue(output.rustSource.contains("_step"), "step function")
        assertTrue(output.rustSource.contains("RotStep::Suspend"), "suspension points")
        assertTrue(output.rustSource.contains("rot_sched_run_until_idle"), "binary drains scheduler")
    }

    @Test
    fun `library entry exposes scheduler instead of draining`() {
        val output =
            generate(
                """
                suspend fun work() { delayTicks(1) }
                fun start() { launch { work() } }
                """.trimIndent(),
                AotOptions(entry = AotEntry.LIBRARY),
            )
        assertTrue(output.rustSource.contains("ma3d_rot_advance"))
        assertTrue(output.rustSource.contains("ma3d_rot_run_until_idle"))
        assertTrue(output.rustSource.contains("ma3d_rot_active_tasks"))
        assertTrue(output.cHeader!!.contains("ma3d_rot_advance"))
    }

    @Test
    fun `suspend main runs as root coroutine`() {
        val output =
            generate(
                """
                suspend fun main() {
                    delayTicks(1)
                    print("awake")
                }
                """.trimIndent(),
            )
        assertTrue(output.rustSource.contains("rot_sched_spawn_root"))
        assertTrue(output.rustSource.contains("rot_sched_task_result"))
    }

    @Test
    fun `plain programs emit no scheduler`() {
        val output = generate("fun main(): Int { return 42 }")
        assertTrue(!output.usesCoroutines)
        assertTrue(!output.rustSource.contains("RotScheduler"))
        assertTrue(!output.cHeader!!.contains("ma3d_rot_advance"))
    }

    @Test
    fun `all coroutine conformance programs generate deterministically`() {
        for ((name, source) in AotPrograms.coroutinePrograms) {
            val first = generate(source, AotOptions(entry = AotEntry.INITIALIZER_ONLY))
            val second = generate(source, AotOptions(entry = AotEntry.INITIALIZER_ONLY))
            assertEquals(first.rustSource, second.rustSource, name)
        }
    }

    @Test
    fun `direct suspend call from plain context is a checker diagnostic`() {
        val result =
            RotlangAot.generate(
                """
                suspend fun work() { delayTicks(1) }
                fun main() { work() }
                """.trimIndent(),
            )
        assertTrue(result is AotResult.Failed, "$result")
    }

    @Test
    fun `nested suspend calls and closures generate`() {
        val output =
            generate(
                """
                suspend fun inner(n: Int): Int {
                    delayTicks(1)
                    return n + 1
                }
                suspend fun outer(): Int {
                    suspend fun step(): Int { return inner(41) }
                    return step()
                }
                launch { print(outer()) }
                """.trimIndent(),
            )
        assertTrue(output.usesCoroutines)
    }
}
