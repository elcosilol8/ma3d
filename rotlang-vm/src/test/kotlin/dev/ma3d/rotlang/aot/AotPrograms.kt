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
        )
}
