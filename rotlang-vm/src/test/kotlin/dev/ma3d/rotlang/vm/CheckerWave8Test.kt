package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.HostParameter
import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.HostSignature
import dev.ma3d.rotlang.RotValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Wave 8 checker depth: numeric flavour of min/max/abs/clamp, unknown
 * fields on object/data/enum at compile time, field assignment rules,
 * bidirectional inference (lambda parameters, generic slots and
 * returns, method dispatch, copy), short-circuit and negative
 * narrowing, and declaration validation.
 */
public class CheckerWave8Test {
    private fun compile(source: String): CompileResult = Rotlang.compile(source, HostRegistry())

    private fun errors(source: String): List<String> =
        when (val result = compile(source)) {
            is CompileResult.Failed -> result.errors.map { it.message }
            is CompileResult.Ok -> fail("expected compile failure, got Ok\nsource:\n$source")
        }

    private fun ok(source: String): List<String> =
        when (val result = compile(source)) {
            is CompileResult.Ok -> result.warnings.map { it.message }
            is CompileResult.Failed ->
                fail("expected compile success, got ${result.errors.map { it.message }}\nsource:\n$source")
        }

    private fun runMain(source: String): RotValue {
        val module = ScriptModule(HostRegistry())
        when (val loaded = module.load(source)) {
            is LoadResult.Ok -> Unit
            is LoadResult.CompileFailed ->
                error("compile failed: ${loaded.errors.map { it.message }}")
            is LoadResult.RuntimeFailed -> error("init failed: ${loaded.error.message}")
        }
        return when (val result = module.call("main", emptyList())) {
            is VmResult.Ok -> result.value
            is VmResult.Err -> error("call main failed: ${result.error.message}")
        }
    }

    @Test
    public fun minMaxAbsClampKeepIntFlavour() {
        // Int in, Int out: no int(...) workaround needed anywhere.
        ok(
            """
            fun extraBolts(upMultishot: Int): Int = min(2, upMultishot)
            fun capped(hp: Int): Int = clamp(hp, 0, 100)
            fun magnitude(delta: Int): Int = abs(delta)
            fun floorOf(x: Float): Int = floor(x)
            fun main(): Int = max(extraBolts(5), capped(250)) + magnitude(-3)
            """.trimIndent(),
        )
        // Any Float widens the result to Float.
        ok(
            """
            fun main(): Float = min(2, 2.5) + max(1.5, 2) + clamp(5, 0.0, 2.0) + abs(-1.5)
            """.trimIndent(),
        )
        // Float result does not fit an Int slot.
        val floatErrors =
            errors(
                """
                fun main(): Int = min(2, 2.5)
                """.trimIndent(),
            )
        assertTrue(floatErrors.any { it.contains("Float") }, "$floatErrors")
        // Non-numeric arguments are checker errors, not runtime throws.
        val stringErrors =
            errors(
                """
                fun main(): Int = min("a", "b")
                """.trimIndent(),
            )
        assertTrue(stringErrors.any { it.contains("numeric") }, "$stringErrors")
        // Runtime values keep the flavour and stay exact past 2^53.
        assertEquals(
            RotValue.StringValue("2|Int|9007199254740993|100"),
            runMain(
                """
                fun main(): String {
                    val big = 9007199254740993
                    return str(min(2, 5)) + "|" + typeOf(max(1, 2)) + "|" +
                        str(max(big, 1)) + "|" + str(clamp(250, 0, 100))
                }
                """.trimIndent(),
            ),
        )
    }

    @Test
    public fun numericBuiltinReferenceInstantiatesFromSlot() {
        ok(
            """
            val smaller: (Int, Int) -> Int = min
            val bigger: (Float, Float) -> Float = max
            fun main(): Int = smaller(3, 7)
            """.trimIndent(),
        )
        val errors =
            errors(
                """
                val smaller: (Int, Int) -> String = min
                fun main(): Int = 1
                """.trimIndent(),
            )
        assertTrue(errors.isNotEmpty(), "$errors")
    }

    @Test
    public fun unknownObjectFieldIsCompileTimeError() {
        val typo =
            errors(
                """
                object Audio {
                    var volume: Float = 0.8
                    var plays: Int = 0
                }
                fun main(): Float = Audio.volme
                """.trimIndent(),
            )
        assertTrue(
            typo.any { it.contains("Unknown field 'volme' on Audio") },
            "$typo",
        )
        // A field far from every member still errors and lists members.
        val far =
            errors(
                """
                object Audio {
                    var volume: Float = 0.8
                }
                fun main(): Float = Audio.reverbAmount
                """.trimIndent(),
            )
        assertTrue(
            far.any {
                it.contains("Unknown field 'reverbAmount' on Audio") &&
                    it.contains("volume")
            },
            "$far",
        )
        // Unknown object method and unknown field assignment too.
        val method =
            errors(
                """
                object Audio {
                    var volume: Float = 0.8
                    fun play(): String = "hit"
                }
                fun main(): String = Audio.stop()
                """.trimIndent(),
            )
        assertTrue(method.isNotEmpty(), "$method")
        val assign =
            errors(
                """
                object Audio {
                    var volume: Float = 0.8
                }
                fun main(): Int {
                    Audio.reverb = 0.5
                    return 1
                }
                """.trimIndent(),
            )
        assertTrue(
            assign.any { it.contains("Unknown field 'reverb' on Audio") },
            "$assign",
        )
        // The declared fields keep working, typed.
        assertEquals(
            RotValue.StringValue("hit@0.5|1"),
            runMain(
                """
                object Audio {
                    fun play(name: String): String {
                        plays += 1
                        return name + "@" + str(volume)
                    }
                    var volume: Float = 0.8
                    var plays: Int = 0
                }
                fun main(): String {
                    Audio.volume = 0.5
                    return Audio.play("hit") + "|" + str(Audio.plays)
                }
                """.trimIndent(),
            ),
        )
    }

    @Test
    public fun unknownDataAndEnumFieldsAreCompileTimeErrors() {
        val data =
            errors(
                """
                data class Player(val name: String, var hp: Int)
                fun main(player: Player): Int = player.mana
                """.trimIndent(),
            )
        assertTrue(
            data.any { it.contains("Unknown field 'mana' on Player") },
            "$data",
        )
        val enumEntry =
            errors(
                """
                enum class Kind(val score: Int) { BAT(10), BRUTE(50) }
                fun main(): Int = Kind.DRAGON.score
                """.trimIndent(),
            )
        assertTrue(
            enumEntry.any { it.contains("Unknown field 'DRAGON' on Kind") },
            "$enumEntry",
        )
        val enumField =
            errors(
                """
                enum class Kind(val score: Int) { BAT(10), BRUTE(50) }
                fun main(kind: Kind): Int = kind.damage
                """.trimIndent(),
            )
        assertTrue(
            enumField.any { it.contains("Unknown field 'damage' on Kind") },
            "$enumField",
        )
        // Enum entries, entries list and valueOf are typed as the enum.
        ok(
            """
            enum class Kind(val score: Int) { BAT(10), BRUTE(50) }
            fun total(): Int {
                var sum = 0
                for (kind in Kind.entries) { sum += kind.score }
                return sum + Kind.valueOf("BAT").score + Kind.BRUTE.ordinal
            }
            """.trimIndent(),
        )
        // Bare method reference explains it must be called.
        val bare =
            errors(
                """
                data class Player(var hp: Int) {
                    fun heal(): Int = hp + 10
                }
                fun main(player: Player): Int = player.heal
                """.trimIndent(),
            )
        assertTrue(
            bare.any { it.contains("method of Player, not a field") },
            "$bare",
        )
    }

    @Test
    public fun fieldAssignmentChecksExistenceMutabilityAndType() {
        val valField =
            errors(
                """
                data class Player(val name: String, var hp: Int)
                fun main(): Int {
                    var player = Player("Ada", 30)
                    player.name = "Bo"
                    return player.hp
                }
                """.trimIndent(),
            )
        assertTrue(
            valField.any { it.contains("'val' field 'Player.name'") },
            "$valField",
        )
        val wrongType =
            errors(
                """
                object Audio { var volume: Float = 0.8 }
                fun main(): Int {
                    Audio.volume = "loud"
                    return 1
                }
                """.trimIndent(),
            )
        assertTrue(
            wrongType.any { it.contains("Audio.volume") && it.contains("Float") },
            "$wrongType",
        )
        // Literal index is field access; computed index is rejected.
        ok(
            """
            data class Player(var hp: Int)
            fun main(player: Player): Int = player["hp"]
            """.trimIndent(),
        )
        val computed =
            errors(
                """
                data class Player(var hp: Int)
                fun main(player: Player, key: String): Int = player[key]
                """.trimIndent(),
            )
        assertTrue(
            computed.any { it.contains("literal field name") },
            "$computed",
        )
        val unknownIndex =
            errors(
                """
                data class Player(var hp: Int)
                fun main(player: Player): Int = player["mana"]
                """.trimIndent(),
            )
        assertTrue(
            unknownIndex.any { it.contains("Unknown field 'mana' on Player") },
            "$unknownIndex",
        )
    }

    @Test
    public fun genericDeclaredTypeFieldsSubstitute() {
        ok(
            """
            data class Box<T>(val value: T)
            fun main(box: Box<Int>): Int = box.value + 1
            """.trimIndent(),
        )
        val errors =
            errors(
                """
                data class Box<T>(val value: T)
                fun main(box: Box<Int>): String = box.value
                """.trimIndent(),
            )
        assertTrue(errors.any { it.contains("Int") }, "$errors")
    }

    @Test
    public fun methodDispatchAndCopyAreTyped() {
        ok(
            """
            data class Player(var hp: Int) {
                fun heal(amount: Int): Int = hp + amount
            }
            fun main(player: Player): Int {
                val healed = player.copy(hp = player.heal(10))
                return healed.hp
            }
            """.trimIndent(),
        )
        // A method that exists on another type is not callable here.
        val wrongReceiver =
            errors(
                """
                data class Player(var hp: Int)
                data class Enemy(var hp: Int) {
                    fun fly(): Int = hp
                }
                fun main(player: Player): Int = player.fly()
                """.trimIndent(),
            )
        assertTrue(
            wrongReceiver.any { it.contains("Unknown method 'fly' on Player") },
            "$wrongReceiver",
        )
        // copy keeps the receiver type, so unknown fields still fail.
        val copyField =
            errors(
                """
                data class Player(var hp: Int)
                fun main(player: Player): Int = player.copy(hp = 1).mana
                """.trimIndent(),
            )
        assertTrue(
            copyField.any { it.contains("Unknown field 'mana' on Player") },
            "$copyField",
        )
    }

    @Test
    public fun lambdaParametersInferFromExpectedType() {
        ok(
            """
            data class Player(var hp: Int)
            val healthOf: (Player) -> Int = { it.hp }
            fun main(player: Player): Int = healthOf(player)
            """.trimIndent(),
        )
        val typo =
            errors(
                """
                data class Player(var hp: Int)
                val healthOf: (Player) -> Int = { it.mana }
                fun main(): Int = 1
                """.trimIndent(),
            )
        assertTrue(
            typo.any { it.contains("Unknown field 'mana' on Player") },
            "$typo",
        )
    }

    @Test
    public fun genericReturnInfersFromExpectedType() {
        ok(
            """
            fun emptyList<T>(): List<T> = []
            fun firstOr<T>(list: List<T>, fallback: T): T {
                if (len(list) > 0) { return list[0] }
                return fallback
            }
            fun main(): Int {
                val names: List<String> = emptyList()
                val count: Int = firstOr([], 42)
                return len(names) + count
            }
            """.trimIndent(),
        )
    }

    @Test
    public fun shortCircuitAndNegativeNarrowing() {
        ok(
            """
            fun label(name: String?): Bool = name != null && name.length > 0
            fun other(name: String?): Bool = name == null || name.length > 0
            sealed class Shape {
                data class Circle(val radius: Float) : Shape
                data class Square(val side: Float) : Shape
            }
            fun area(shape: Shape): Float {
                if (shape !is Circle) { return 0.0 }
                return shape.radius * shape.radius
            }
            fun wide(shape: Shape): Bool = shape is Circle && shape.radius > 1.0
            """.trimIndent(),
        )
    }

    @Test
    public fun declarationValidation() {
        val duplicateField =
            errors(
                """
                data class Player(var hp: Int, var hp: Int)
                fun main(): Int = 1
                """.trimIndent(),
            )
        assertTrue(
            duplicateField.any { it.contains("Duplicate field 'hp'") },
            "$duplicateField",
        )
        val duplicateEntry =
            errors(
                """
                enum class Kind { BAT, BAT }
                fun main(): Int = 1
                """.trimIndent(),
            )
        assertTrue(
            duplicateEntry.any { it.contains("Duplicate enum entry 'BAT'") },
            "$duplicateEntry",
        )
        val badSupertype =
            errors(
                """
                data class Circle(val radius: Float) : Missing
                fun main(): Int = 1
                """.trimIndent(),
            )
        assertTrue(
            badSupertype.any { it.contains("Unknown supertype 'Missing'") },
            "$badSupertype",
        )
        val badInitializer =
            errors(
                """
                object Audio { var volume: Float = "loud" }
                fun main(): Int = 1
                """.trimIndent(),
            )
        assertTrue(
            badInitializer.any { it.contains("Audio.volume") },
            "$badInitializer",
        )
        val clash =
            errors(
                """
                data class Player(var hp: Int) {
                    fun hp(): Int = hp
                }
                fun main(): Int = 1
                """.trimIndent(),
            )
        assertTrue(
            clash.any { it.contains("both a field and a method") },
            "$clash",
        )
    }

    @Test
    public fun selfAssignmentAndComparisonWarn() {
        val warnings =
            ok(
                """
                fun main(): Int {
                    var hp = 10
                    hp = hp
                    if (hp == hp) { hp += 1 }
                    return hp
                }
                """.trimIndent(),
            )
        assertTrue(warnings.any { it.contains("Self-assignment") }, "$warnings")
        assertTrue(warnings.any { it.contains("Comparing 'hp' with itself") }, "$warnings")
    }

    @Test
    public fun sumProductAndReverseKeepFlavour() {
        ok(
            """
            fun total(xs: List<Int>): Int = sum(xs) + product(xs)
            fun flipped(name: String): String = reverse(name)
            fun backwards(xs: List<Int>): List<Int> = reverse(xs)
            """.trimIndent(),
        )
        val errors =
            errors(
                """
                fun main(): Int = sum(["a", "b"])
                """.trimIndent(),
            )
        assertTrue(errors.any { it.contains("List of numbers") }, "$errors")
        assertEquals(
            RotValue.StringValue("6|24|tac"),
            runMain(
                """
                fun main(): String =
                    str(sum([1, 2, 3])) + "|" + str(product([2, 3, 4])) +
                        "|" + reverse("cat")
                """.trimIndent(),
            ),
        )
    }

    @Test
    public fun shadowingBuiltinAndDuplicateTypeBranchWarn() {
        val warnings =
            ok(
                """
                fun min(a: Int, b: Int): Int = a
                sealed class Shape {
                    data class Circle(val radius: Float) : Shape
                    object Empty : Shape
                }
                fun label(shape: Shape): String {
                    return when (shape) {
                        is Circle -> "round"
                        is Circle -> "again"
                        else -> "other"
                    }
                }
                fun main(): Int = min(1, 2)
                """.trimIndent(),
            )
        assertTrue(
            warnings.any { it.contains("shadows the builtin") },
            "$warnings",
        )
        assertTrue(
            warnings.any { it.contains("Duplicate when branch for type Circle") },
            "$warnings",
        )
    }

    @Test
    public fun hostNamedArgumentsAreTypeChecked() {
        val registry = HostRegistry()
        registry.register(
            HostSignature(
                "spawnEnemy",
                listOf(
                    HostParameter("kind", "String"),
                    HostParameter("hp", "Int"),
                ),
                "Int",
            ),
        ) { RotValue.IntValue(1) }
        val result =
            Rotlang.compile(
                """
                fun main(): Int = spawnEnemy(hp = "lots", kind = "bat")
                """.trimIndent(),
                registry,
            )
        assertTrue(result is CompileResult.Failed, "$result")
        val messages = (result as CompileResult.Failed).errors.map { it.message }
        assertTrue(
            messages.any {
                it.contains("'hp'") && it.contains("expects Int")
            },
            "$messages",
        )
        // Correct named call compiles.
        val okResult =
            Rotlang.compile(
                """
                fun main(): Int = spawnEnemy(hp = 30, kind = "bat")
                """.trimIndent(),
                registry,
            )
        assertTrue(okResult is CompileResult.Ok, "$okResult")
    }

    @Test
    public fun argumentErrorsNameTheParameter() {
        val errors =
            errors(
                """
                fun heal(amount: Int): Int = amount
                fun main(): Int = heal("lots")
                """.trimIndent(),
            )
        assertTrue(
            errors.any {
                it.contains("Argument 1 ('amount') of 'heal' expects Int")
            },
            "$errors",
        )
    }

    @Test
    public fun safeAccessStillChecksDeclaredFields() {
        val good =
            """
            data class Player(var hp: Int)
            fun read(player: Player?): Int = player?.hp ?: 0
            fun main(): Int = read(Player(7)) + read(null)
            """.trimIndent()
        assertEquals(RotValue.IntValue(7), runMain(good))
        val bad =
            errors(
                """
                data class Player(var hp: Int)
                fun read(player: Player?): Int = player?.mana ?: 0
                """.trimIndent(),
            )
        assertTrue(bad.any { "Unknown field 'mana' on Player" in it }, "$bad")
    }

    @Test
    public fun unionFieldAccessNeedsFieldOnEveryMember() {
        val good =
            """
            data class Circle(val radius: Float, val label: String)
            data class Square(val side: Float, val label: String)
            fun describe(shape: Circle | Square): String = shape.label
            fun main(): String = describe(Circle(1.0, "round"))
            """.trimIndent()
        ok(good)
        val bad =
            errors(
                """
                data class Circle(val radius: Float)
                data class Square(val side: Float)
                fun describe(shape: Circle | Square): Float = shape.radius
                """.trimIndent(),
            )
        assertTrue(bad.isNotEmpty(), "union member without field must fail")
    }

    @Test
    public fun negatedMembershipAndTypeTestsNarrow() {
        val source =
            """
            data class Circle(val radius: Float)
            data class Square(val side: Float)
            fun radiusOr(shape: Circle | Square): Float {
                if (shape !is Circle) {
                    return shape.side
                }
                return shape.radius
            }
            fun main(): Int {
                val banned = [3, 7]
                var allowed = 0
                for (id in [1, 3, 4, 7, 9]) {
                    if (id !in banned) {
                        allowed += 1
                    }
                }
                return allowed
            }
            """.trimIndent()
        assertEquals(RotValue.IntValue(3), runMain(source))
    }

    @Test
    public fun objectMethodsSeeLaterPropertiesAndMutateThem() {
        val source =
            """
            object Audio {
                fun play(track: String): String {
                    plays += 1
                    lastTrack = track
                    return track
                }
                var plays: Int = 0
                var lastTrack: String = ""
            }
            fun main(): Int {
                Audio.play("hit")
                Audio.play("jump")
                return Audio.plays
            }
            """.trimIndent()
        assertEquals(RotValue.IntValue(2), runMain(source))
    }

    @Test
    public fun unknownNamedArgumentSuggestsParameter() {
        val bad =
            errors(
                """
                fun heal(amount: Int): Int = amount
                fun main(): Int = heal(amout = 5)
                """.trimIndent(),
            )
        assertTrue(
            bad.any { "no parameter named 'amout'" in it && "did you mean 'amount'" in it },
            "$bad",
        )
    }

    @Test
    public fun lambdaIfElseIsTheLambdaValue() {
        val source =
            """
            fun classify(hp: Int): String {
                val label = { value: Int -> if (value > 0) { "alive" } else { "dead" } }
                return label(hp)
            }
            fun main(): String = classify(3) + "/" + classify(0)
            """.trimIndent()
        assertEquals(RotValue.StringValue("alive/dead"), runMain(source))
    }

    @Test
    public fun lambdaReturningListLiteralParses() {
        val source =
            """
            fun pair(value: Int): List<Int> {
                val make = { input: Int -> [input, input * 10] }
                return make(value)
            }
            fun main(): Int = pair(4)[1]
            """.trimIndent()
        assertEquals(RotValue.IntValue(40), runMain(source))
    }
}
