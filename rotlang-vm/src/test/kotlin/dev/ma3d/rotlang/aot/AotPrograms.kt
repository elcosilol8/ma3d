package dev.ma3d.rotlang.aot

/**
 * Shared AOT conformance programs: each runs on the VM (initializer output)
 * and, when a Rust toolchain is present, as a compiled native binary; the
 * outputs must match line for line. Programs print their results so the
 * comparison needs no result marshaling.
 */
internal object AotPrograms {
    public val all: List<Pair<String, String>> =
        listOf(
            "hello-arithmetic" to
                """
                val name = "Rotlang"
                print("Hello, ${'$'}name!")
                print("2 + 3 * 4 = ${'$'}{2 + 3 * 4}")
                print(7 / 2)
                print(7.0 / 2)
                print(7 % 3)
                print(-7 % 3)
                print(2 ** 10)
                print(1 + 2.5)
                print(0x10 + 1_000)
                """.trimIndent(),
            "fibonacci-closures" to
                """
                fun fib(n: Int): Int {
                    if n < 2 { return n }
                    return fib(n - 1) + fib(n - 2)
                }
                print(map(range(10)) { fib(it) })
                fun makeCounter(start: Int) {
                    var count = start
                    return {
                        count = count + 1
                        count
                    }
                }
                val a = makeCounter(10)
                print(a())
                print(a())
                val b = makeCounter(100)
                print(b())
                """.trimIndent(),
            "higher-order" to
                """
                val numbers = range(1, 21)
                val evens = filter(numbers) { it % 2 == 0 }
                val squares = map(evens) { it * it }
                val total = reduce(squares, 0) { acc, n -> acc + n }
                print(evens)
                print(total)
                print(sum(numbers))
                print(sortBy(["ccc", "a", "bb"]) { len(it) })
                print(any(numbers) { it > 19 })
                print(find(numbers) { it % 7 == 0 })
                """.trimIndent(),
            "maps-and-lists" to
                """
                var player = {name: "Ada", hp: 30, pos: [4, 7]}
                player.hp = player.hp - 12
                player["shield"] = true
                print(player.name + " hp=" + str(player.hp))
                print(keys(player))
                print(getOr(player, "mana", 0))
                print(player.missing ?: "none")
                var items = [1, 2, 3]
                items[0] = 99
                print(items)
                print([0, ...items, 4])
                print({a: 1, ...{b: 2, a: 3}})
                print(len(items))
                print(items.length)
                print(2 in items)
                print("hp" in player)
                """.trimIndent(),
            "control-flow" to
                """
                var total = 0
                for (i in 1..10) { total += i }
                print(total)
                var n = 0
                while n < 5 {
                    n += 1
                    if n == 3 { continue }
                    print(n)
                }
                for (ch in "rot") { print(ch) }
                for (key in {b: 1, a: 2}) { print(key) }
                var countdown = 3
                do {
                    print(countdown)
                    countdown -= 1
                } while countdown > 0
                print(if total > 50 { "big" } else { "small" })
                """.trimIndent(),
            "match-and-types" to
                """
                fun describe(value): String {
                    return when (value) {
                        0 -> "zero"
                        1, 2, 3 -> "small"
                        4..10 -> "medium"
                        n is Int -> "big int ${'$'}n"
                        s is String -> "string of ${'$'}{len(s)}"
                        else -> "something else"
                    }
                }
                print(describe(0))
                print(describe(2))
                print(describe(7))
                print(describe(42))
                print(describe("rotlang"))
                print(describe(true))
                print(42 is Int)
                print(42 is String)
                print(null ?: "fallback")
                val maybe = null
                print(maybe?.length)
                """.trimIndent(),
            "exceptions" to
                """
                fun risky(n: Int): Int {
                    if n < 0 { throw "negative: ${'$'}n" }
                    return 100 / n
                }
                try {
                    print(risky(4))
                    print(risky(-1))
                    print("unreachable")
                } catch (e) {
                    print("caught: " + str(e))
                }
                try {
                    print(1 / 0)
                } catch (e) {
                    print(e.kind)
                    print(e.message)
                }
                var seen = 0
                for (i in 1..5) {
                    try {
                        if i == 3 { break }
                        seen += i
                    } catch (e) {
                        seen = -1
                    }
                }
                print(seen)
                fun early(): Int {
                    try {
                        return 7
                    } catch (e) {
                        return -1
                    }
                }
                print(early())
                """.trimIndent(),
            "strings-and-builtins" to
                """
                print(upper("rot"))
                print(lower("LANG"))
                print(trim("  x  "))
                print(split("a,b,c", ","))
                print(join([1, 2, 3], "-"))
                print(substring("rotlang", 3))
                print(replace("aaa", "a", "b"))
                print(indexOf("rotlang", "lang"))
                print(repeat("ab", 3))
                print("abc"[1])
                print(str([1, "two", true, null]))
                print(typeOf(1.5))
                print(int("42") + 1)
                print(float(3))
                print(abs(-5))
                print(min(3, 7))
                print(clamp(15, 0, 10))
                print(floor(3.7))
                print(sqrt(16.0))
                print(sort([3, 1, 2]))
                print(reverse([1, 2, 3]))
                print(hashCode("rot") == hashCode("rot"))
                """.trimIndent(),
            "globals-and-defaults" to
                """
                var score = 0
                val bonus = 5
                fun addScore(points: Int, multiplier: Int = 2): Int {
                    score += points * multiplier + bonus
                    return score
                }
                print(addScore(10))
                print(addScore(1, multiplier = 100))
                print(score)
                fun greet(name: String = "world"): String { return "hi " + name }
                print(greet())
                print(greet(name = "rot"))
                """.trimIndent(),
            "nested-closures" to
                """
                fun adder(base: Int) {
                    return { x -> { y -> base + x + y } }
                }
                val add10 = adder(10)
                val add15 = add10(5)
                print(add15(1))
                var factor = 3
                val scaled = map([1, 2, 3]) { it * factor }
                factor = 100
                print(scaled)
                print(map([1, 2]) { it * factor })
                """.trimIndent(),
            "generators" to
                """
                fun squares(n: Int) {
                    for (i in 1..n) {
                        yield i * i
                    }
                }
                print(squares(5))
                fun evens(limit: Int) {
                    var i = 0
                    while (true) {
                        if (i > limit) { return }
                        yield i
                        i += 2
                    }
                }
                print(evens(10))
                fun withTry() {
                    try {
                        yield 1
                        throw "stop"
                    } catch (e) {
                        yield 2
                    }
                    yield 3
                }
                print(withTry())
                val gen = { yield 7; yield 8 }
                print(gen(0))
                print(sum(squares(4)))
                """.trimIndent(),
            "json-roundtrip" to
                """
                val json = "{\"name\": \"Ada\", \"hp\": 30, \"tags\": [\"a\", \"b\"], " +
                    "\"pos\": {\"x\": 1.5, \"y\": -2}, \"alive\": true, \"pet\": null}"
                val doc = jsonParse(json)
                print(doc.name)
                print(doc.hp + 1)
                print(doc.tags)
                print(doc.pos.x + doc.pos.y)
                print(doc.alive)
                print(doc.pet)
                print(jsonStringify(doc))
                print(jsonStringify([1, 2.5, "x\ny", true, null, {k: [3]}]))
                print(jsonParse("[1, 2.0, 1e3, -0.5]"))
                print(jsonParse("\"\\u0041\\u00e9\""))
                try {
                    jsonParse("{bad}")
                    print("no error")
                } catch (e) {
                    print(e.kind)
                }
                try {
                    jsonStringify({f: len})
                    print("no error")
                } catch (e) {
                    print(e.kind)
                }
                """.trimIndent(),
            "regex-builtins" to
                """
                print(regexMatch("[0-9]+", "12345"))
                print(regexMatch("[0-9]+", "12a45"))
                print(regexFind("[0-9]+", "abc123def456"))
                print(regexFind("z+", "abc"))
                print(regexReplace("[0-9]+", "a1b22c333", "#"))
                print(regexReplace("(\\w+)@(\\w+)", "user@host", "$2.$1"))
                print(regexReplace("(?<word>[a-z]+)", "hi there", "[$" + "word]"))
                print(regexMatch("a{2,3}b?", "aab"))
                print(regexMatch("(ab|cd)+", "abcdab"))
                print(regexFind("\\b\\w{3}\\b", "a bb ccc dddd"))
                print(regexReplace("\\s+", "a  b\tc", "-"))
                print(regexMatch("[^0-9]*", "abc"))
                print(regexFind("a+?", "aaa"))
                try {
                    regexMatch("(", "x")
                    print("no error")
                } catch (e) {
                    print(e.kind)
                }
                """.trimIndent(),
            "data-sealed-enum" to
                """
                data class Player(val name: String, var hp: Int)
                sealed class Shape {
                    data class Circle(val radius: Float) : Shape
                    data class Rect(val w: Float, val h: Float) : Shape
                    object Empty : Shape
                }
                enum class Dir { NORTH, SOUTH, EAST, WEST }
                fun area(shape: Shape): Float {
                    return when (shape) {
                        is Circle -> 3.0 * shape.radius * shape.radius
                        is Rect -> shape.w * shape.h
                        is Empty -> 0.0
                    }
                }
                val hero = Player("Ada", 30)
                print(hero.name)
                print(hero.hp)
                print(area(Circle(2.0)))
                print(area(Rect(3.0, 4.0)))
                print(area(Empty))
                print(Dir.NORTH)
                print(Dir.SOUTH.ordinal)
                """.trimIndent(),
            "generics-and-extensions" to
                """
                fun <T> identityOf(value: T): T { return value }
                fun <T> firstOf(items: List<T>): T { return items[0] }
                print(identityOf(42))
                print(identityOf("rot"))
                print(firstOf([10, 20, 30]))
                print(firstOf(["a", "b"]))
                fun Int.doubled(): Int { return this * 2 }
                print(21.doubled())
                """.trimIndent(),
        )
}
