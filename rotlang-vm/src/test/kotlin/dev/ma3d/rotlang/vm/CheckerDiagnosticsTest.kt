package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.HostRegistry
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Checker diagnostics wave: did-you-mean suggestions, early-exit null
 * narrowing, when exhaustiveness/duplicates, constant division by zero
 * and lambda parameter inference from higher-order builtins.
 */
class CheckerDiagnosticsTest {
    private fun compile(source: String): CompileResult = Rotlang.compile(source, HostRegistry())

    private fun errors(source: String): List<String> =
        when (val result = compile(source)) {
            is CompileResult.Failed -> result.errors.map { it.message }
            is CompileResult.Ok -> fail("expected compile failure, got Ok\nsource:\n$source")
        }

    private fun warnings(source: String): List<String> =
        when (val result = compile(source)) {
            is CompileResult.Ok -> result.warnings.map { it.message }
            is CompileResult.Failed ->
                fail("expected compile success, got ${result.errors}\nsource:\n$source")
        }

    @Test
    fun `did you mean for variable function type and field`() {
        val variableErrors =
            errors(
                """
                fun main(): Int {
                    val health = 10
                    return helth
                }
                """.trimIndent(),
            )
        assertTrue(variableErrors.any { it.contains("did you mean 'health'") }, "$variableErrors")

        val functionErrors =
            errors(
                """
                fun heal(amount: Int): Int { return amount }
                fun main(): Int { return hael(3) }
                """.trimIndent(),
            )
        assertTrue(functionErrors.any { it.contains("did you mean 'heal'") }, "$functionErrors")

        val typeErrors =
            errors(
                """
                fun main(value: Strng): Int { return 1 }
                """.trimIndent(),
            )
        assertTrue(typeErrors.any { it.contains("did you mean 'String'") }, "$typeErrors")

        val fieldErrors =
            errors(
                """
                data class Player(val name: String, var hp: Int)
                fun main(player: Player): Int { return player.hq }
                """.trimIndent(),
            )
        assertTrue(fieldErrors.any { it.contains("did you mean 'hp'") }, "$fieldErrors")
    }

    @Test
    fun `early exit narrows nullable for rest of block`() {
        // Compiles: after the guard return, name is non-null.
        warnings(
            """
            fun greet(name: String?): Int {
                if (name == null) { return 0 }
                return name.length
            }
            """.trimIndent(),
        )
        // Without the guard, the same access is an error (or at least the
        // nullable type is not silently accepted as String).
        val unguarded =
            compile(
                """
                fun greet(name: String?): String {
                    val text: String = name
                    return text
                }
                """.trimIndent(),
            )
        assertTrue(unguarded is CompileResult.Failed, "expected failure, got $unguarded")
    }

    @Test
    fun `value when over closed type must be exhaustive`() {
        val boolErrors =
            errors(
                """
                fun label(flag: Bool): String {
                    return when (flag) {
                        true -> "yes"
                    }
                }
                """.trimIndent(),
            )
        assertTrue(boolErrors.any { it.contains("not exhaustive") }, "$boolErrors")

        val sealedErrors =
            errors(
                """
                sealed class Shape {
                    data class Circle(val radius: Float) : Shape
                    object Empty : Shape
                }
                fun label(shape: Shape): String {
                    return when (shape) {
                        is Circle -> "round"
                    }
                }
                """.trimIndent(),
            )
        assertTrue(sealedErrors.any { it.contains("not exhaustive") }, "$sealedErrors")

        // Exhaustive forms compile.
        warnings(
            """
            enum class Dir { NORTH, SOUTH }
            fun label(dir: Dir): String {
                return when (dir) {
                    Dir.NORTH -> "n"
                    Dir.SOUTH -> "s"
                }
            }
            """.trimIndent(),
        )
    }

    @Test
    fun `duplicate and unreachable when branches warn`() {
        val duplicate =
            warnings(
                """
                fun label(n: Int): String {
                    return when (n) {
                        1 -> "one"
                        1 -> "uno"
                        else -> "many"
                    }
                }
                """.trimIndent(),
            )
        assertTrue(duplicate.any { it.contains("Duplicate when branch") }, "$duplicate")

        val unreachable =
            warnings(
                """
                fun label(n: Int): String {
                    return when (n) {
                        else -> "any"
                        1 -> "one"
                    }
                }
                """.trimIndent(),
            )
        assertTrue(unreachable.any { it.contains("Unreachable when branch") }, "$unreachable")
    }

    @Test
    fun `constant division by zero warns`() {
        val messages =
            warnings(
                """
                fun main(): Int { return 10 / 0 }
                """.trimIndent(),
            )
        assertTrue(
            messages.any { it.contains("zero", ignoreCase = true) },
            "expected division-by-zero warning, got $messages",
        )
    }

    @Test
    fun `lambda parameter inferred from builtin element type`() {
        // it: Player is inferred from List<Player>, so it.hp checks and
        // it.hq is caught with a suggestion.
        warnings(
            """
            data class Player(val name: String, var hp: Int)
            fun totalHp(players: List<Player>): List<Int> {
                return map(players) { it.hp }
            }
            """.trimIndent(),
        )
        val badField =
            errors(
                """
                data class Player(val name: String, var hp: Int)
                fun totalHp(players: List<Player>): List<Int> {
                    return map(players) { it.hq }
                }
                """.trimIndent(),
            )
        assertTrue(badField.any { it.contains("did you mean 'hp'") }, "$badField")
    }
}
