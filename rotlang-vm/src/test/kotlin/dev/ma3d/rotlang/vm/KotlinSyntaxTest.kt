package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.RotValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Rotlang's primary syntax is Kotlin-inspired with its own identity:
 * fun/val, brace + trailing + receiver lambdas, when, data/sealed/enum/
 * object/companion, extensions, infix/operators, delegates, scene and
 * archetype declarations. Legacy fn/let/match spellings keep working.
 */
public class KotlinSyntaxTest {
    private fun run(source: String): ScriptModule {
        val module = ScriptModule(HostRegistry())
        when (val loaded = module.load(source)) {
            is LoadResult.Ok -> Unit
            is LoadResult.CompileFailed ->
                error("compile failed: ${loaded.errors.map { it.message }}")
            is LoadResult.RuntimeFailed -> error("init failed: ${loaded.error.message}")
        }
        return module
    }

    private fun call(
        module: ScriptModule,
        name: String,
        vararg args: RotValue,
    ): RotValue =
        when (val result = module.call(name, args.toList())) {
            is VmResult.Ok -> result.value
            is VmResult.Err -> error("call $name failed: ${result.error.message}")
        }

    private fun mainOf(source: String): RotValue = call(run(source), "main")

    @Test
    public fun funValWhenTemplatesAndNullables() {
        val source =
            """
            val greeting = "hola"
            var count = 0
            fun classify(n: Int): String {
                return when {
                    n < 0 -> "negative"
                    n == 0 -> "zero"
                    n in 1..9 -> "small"
                    else -> "big"
                }
            }
            fun label(n: Int?): String = "${'$'}greeting ${'$'}{n ?: -1} ${'$'}{classify(n ?: 0)}"
            fun main(): String {
                count += 1
                return label(7) + "|" + label(null) + "|" + str(count)
            }
            """.trimIndent()
        assertEquals(RotValue.StringValue("hola 7 small|hola -1 zero|1"), mainOf(source))
    }

    @Test
    public fun whenSubjectForms() {
        val source =
            """
            fun describe(n: Int): String {
                return when (n) {
                    0 -> "zero"
                    1, 2, 3 -> "small"
                    in 4..10 -> "medium"
                    !in 0..100 -> "far"
                    else -> "large"
                }
            }
            fun main(): String =
                describe(0) + "," + describe(2) + "," + describe(7) + "," +
                    describe(50) + "," + describe(500)
            """.trimIndent()
        assertEquals(
            RotValue.StringValue("zero,small,medium,large,far"),
            mainOf(source),
        )
    }

    @Test
    public fun braceTrailingAndReceiverLambdas() {
        val source =
            """
            fun applyTwice(value: Int, transform: (Int) -> Int): Int =
                transform(transform(value))
            fun configure(id: Int, build: Int.() -> Any): Int {
                build(id)
                return id
            }
            var configured = 0
            var receiverSeen = 0
            fun main(): Int {
                val doubled = applyTwice(3) { it * 2 }
                val sum = reduce([1, 2, 3, 4], 0) { acc, n -> acc + n }
                configure(41) { configured = it + 1 }
                configure(9) { receiverSeen = this }
                return doubled + sum + configured + receiverSeen
            }
            """.trimIndent()
        // 12 + 10 + 42 + 9
        assertEquals(RotValue.IntValue(73), mainOf(source))
    }

    @Test
    public fun extensionInfixAndOperatorFunctions() {
        val source =
            """
            data class Vec(val x: Float, val y: Float)
            fun Int.doubled(): Int = this * 2
            infix fun Int.plusTimes(other: Int): Int = this + other * 10
            operator fun Vec.plus(other: Vec): Vec = Vec(x + other.x, y + other.y)
            operator fun Vec.unaryMinus(): Vec = Vec(-x, -y)
            operator fun Vec.compareTo(other: Vec): Int {
                val mine = x * x + y * y
                val theirs = other.x * other.x + other.y * other.y
                if (mine < theirs) { return -1 }
                if (mine > theirs) { return 1 }
                return 0
            }
            fun main(): String {
                val sum = Vec(1.0, 2.0) + Vec(3.0, 4.0)
                val neg = -Vec(1.0, -2.0)
                val order = if (Vec(1.0, 0.0) < Vec(2.0, 0.0)) { "lt" } else { "ge" }
                return "${'$'}{21.doubled()}|${'$'}{1 plusTimes 2}|${'$'}{sum.x},${'$'}{sum.y}|" +
                    "${'$'}{neg.x},${'$'}{neg.y}|${'$'}order|${'$'}{"a" + "b"}|${'$'}{1 + 2}"
            }
            """.trimIndent()
        assertEquals(
            RotValue.StringValue("42|21|4.0,6.0|-1.0,2.0|lt|ab|3"),
            mainOf(source),
        )
    }

    @Test
    public fun dataClassCopyEqualsHashToStringDestructuring() {
        val source =
            """
            data class Player(val name: String, var hp: Int = 100, val speed: Float = 90.0) {
                fun isAlive(): Bool = hp > 0
                companion object {
                    fun create(name: String): Player = Player(name, 50)
                }
            }
            fun main(): String {
                val ada = Player("Ada")
                val hurt = ada.copy(hp = 30)
                val same = Player("Ada", 100, 90.0)
                val (name, hp) = hurt
                val created = Player.create("Bo")
                return ada.toString() + "|" + str(ada == same) + "|" +
                    str(ada.hashCode() == same.hashCode()) + "|" + name + ":" + str(hp) +
                    "|" + str(hurt.isAlive()) + "|" + str(created.hp)
            }
            """.trimIndent()
        assertEquals(
            RotValue.StringValue(
                "Player(name=Ada, hp=100, speed=90.0)|true|true|Ada:30|true|50",
            ),
            mainOf(source),
        )
    }

    @Test
    public fun sealedWhenIsExhaustiveWithoutElse() {
        val source =
            """
            sealed class Shape {
                data class Circle(val radius: Float) : Shape
                data class Square(val side: Float) : Shape
                object Empty : Shape
            }
            fun area(shape: Shape): Float {
                return when (shape) {
                    is Circle -> 3.0 * shape.radius * shape.radius
                    is Square -> shape.side * shape.side
                    is Empty -> 0.0
                }
            }
            fun main(): String {
                val shapes: List<Shape> = [Circle(2.0), Square(3.0), Empty]
                var total = 0.0
                for (shape in shapes) { total += area(shape) }
                return str(total) + "|" + str(Circle(1.0) is Shape)
            }
            """.trimIndent()
        val module = run(source)
        assertEquals(RotValue.StringValue("21.0|true"), call(module, "main"))
    }

    @Test
    public fun enumClassEntriesValuesAndWhen() {
        val source =
            """
            enum class Kind(val score: Int, val sprite: String, val size: Float) {
                BAT(10, "bat", 24.0), BRUTE(50, "brute", 40.0), BOSS(500, "boss", 72.0);
                fun isBoss(): Bool = this == Kind.BOSS
            }
            fun reward(kind: Kind): Int {
                return when (kind) {
                    Kind.BAT -> 1
                    Kind.BRUTE -> 5
                    Kind.BOSS -> 50
                }
            }
            fun main(): String {
                val names = map(Kind.values(), { it.name })
                return join(names, ",") + "|" + str(Kind.BRUTE.score) + "|" +
                    str(Kind.BRUTE.ordinal) + "|" + str(reward(Kind.BOSS)) + "|" +
                    str(Kind.valueOf("BAT").sprite) + "|" + str(Kind.BOSS.isBoss()) +
                    "|" + str(len(Kind.entries)) + "|" + str(Kind.BOSS.size)
            }
            """.trimIndent()
        assertEquals(
            RotValue.StringValue("BAT,BRUTE,BOSS|50|1|50|bat|true|3|72.0"),
            mainOf(source),
        )
    }

    @Test
    public fun objectSingletonAndCompanion() {
        val source =
            """
            object Audio {
                var volume: Float = 0.8
                var plays: Int = 0
                fun play(name: String): String {
                    plays += 1
                    return name + "@" + str(volume)
                }
            }
            fun main(): String {
                val first = Audio.play("hit")
                Audio.volume = 0.5
                return first + "|" + Audio.play("coin") + "|" + str(Audio.plays)
            }
            """.trimIndent()
        assertEquals(RotValue.StringValue("hit@0.8|coin@0.5|2"), mainOf(source))
    }

    @Test
    public fun delegatesLazyAndObservable() {
        val source =
            """
            var lazyRuns = 0
            val config by lazy {
                lazyRuns += 1
                { volume: 7 }
            }
            var observed = ""
            var hp by observable(100) { old, new ->
                observed = observed + str(old) + "->" + str(new) + ";"
            }
            fun main(): String {
                val first = config.volume
                val second = config.volume
                hp = 80
                hp -= 30
                return str(first) + "," + str(second) + "," + str(lazyRuns) +
                    "|" + str(hp) + "|" + observed
            }
            """.trimIndent()
        assertEquals(
            RotValue.StringValue("7,7,1|50|100->80;80->50;"),
            mainOf(source),
        )
    }

    @Test
    public fun sceneAndArchetypeDeclarations() {
        val source =
            """
            archetype bat { hp = 30.0; sprite = "bat"; score = 10 }
            archetype brute { hp = 90.0; sprite = "brute"; score = 50 }
            var log = ""
            scene menu {
                enter { log = log + "enter;" }
                tick { log = log + "tick" + str(dt) + ";" }
                draw { log = log + "draw;" }
            }
            fun main(): String {
                sceneEnter("menu")
                sceneTick("menu", 0.5)
                sceneDraw("menu")
                sceneTick("missing", 0.5)
                return log + "|" + archetype("bat").sprite + "|" +
                    str(archetype("brute").hp) + "|" + join(archetypeNames(), ",") +
                    "|" + str(sceneHas("menu"))
            }
            """.trimIndent()
        assertEquals(
            RotValue.StringValue("enter;tick0.5;draw;|bat|90.0|bat,brute|true"),
            mainOf(source),
        )
    }

    @Test
    public fun genericsVarianceAndLocalFunctions() {
        val source =
            """
            data class Box<T>(val value: T)
            fun <T> firstOr(items: List<T>, fallback: T): T {
                if (isEmpty(items)) { return fallback }
                return items[0]
            }
            fun total(values: List<out Int>): Int = sum(values)
            fun main(): String {
                fun shout(text: String): String = upper(text) + "!"
                val box = Box(41)
                return shout("rot") + "|" + str(box.value + 1) + "|" +
                    str(firstOr([7, 8], 0)) + "|" + str(total([1, 2, 3]))
            }
            """.trimIndent()
        assertEquals(RotValue.StringValue("ROT!|42|7|6"), mainOf(source))
    }

    @Test
    public fun legacySyntaxStillRuns() {
        val source =
            """
            let speed = 3.0
            var pickups = 0
            fn tick(dt: Float, touching: Bool) -> Float {
                if (touching) { pickups += 1 }
                return speed * dt
            }
            fn describe(n: Int) -> String {
                return match n {
                    0 -> "zero"
                    1 | 2 -> "small"
                    _ -> "big"
                }
            }
            fn main() -> String {
                val doubled = map([1, 2], fn(x) => x * 2)
                return describe(2) + "|" + str(tick(2.0, true)) + "|" +
                    str(pickups) + "|" + str(doubled)
            }
            """.trimIndent()
        assertEquals(RotValue.StringValue("small|6.0|1|[2, 4]"), mainOf(source))
    }

    @Test
    public fun formatterEmitsNewSyntaxAndIsIdempotent() {
        val legacy =
            "let speed=3.0\nfn tick(dt:Float)->Float{return speed*dt}\n" +
                "fn main(){let xs=map([1,2],fn(x)=>x*2)print(match 2{1->\"a\",_->\"z\"})}\n"
        val formatted = AstFormatter.formatSource(legacy) ?: error("format failed")
        assertTrue("val speed = 3.0" in formatted, formatted)
        assertTrue("fun tick(dt: Float): Float" in formatted, formatted)
        assertTrue("when (2)" in formatted, formatted)
        assertTrue("else ->" in formatted, formatted)
        assertTrue("{ x -> x * 2 }" in formatted, formatted)
        assertEquals(formatted, AstFormatter.formatSource(formatted))
    }

    @Test
    public fun formatterRoundTripsTypeDeclarations() {
        val source =
            """
            data class Player(val name: String, var hp: Int = 100) {
                fun isAlive(): Bool = hp > 0
            }
            sealed class Shape {
                data class Circle(val radius: Float) : Shape
                object Empty : Shape
            }
            enum class Kind(val score: Int) { BAT(10), BOSS(500) }
            scene menu {
                tick { print(dt) }
            }
            archetype bat { hp = 30.0; sprite = "bat" }
            fun main(): Int = Player("Ada").hp
            """.trimIndent()
        val formatted = AstFormatter.formatSource(source) ?: error("format failed")
        assertTrue("data class Player(val name: String, var hp: Int = 100)" in formatted, formatted)
        assertTrue("sealed class Shape" in formatted, formatted)
        assertTrue("enum class Kind(val score: Int)" in formatted, formatted)
        assertTrue("scene menu" in formatted, formatted)
        assertTrue("archetype bat" in formatted, formatted)
        assertTrue("__rot_" !in formatted, formatted)
        assertEquals(formatted, AstFormatter.formatSource(formatted))
        assertEquals(RotValue.IntValue(100), mainOf(formatted))
    }
}
