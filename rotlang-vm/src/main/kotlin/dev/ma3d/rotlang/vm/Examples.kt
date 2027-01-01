package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.RotValue

/**
 * The Rotlang example library: complete programs exercising the language,
 * each with its expected output and (optionally) the value of calling
 * `main()`. Used by the conformance tests, docs and the CLI `rot examples`.
 */
public data class RotExample(
    public val name: String,
    public val title: String,
    public val source: String,
    public val expectedOutput: List<String>,
    public val expectedMain: RotValue? = null,
)

public object RotExamples {
    public val all: List<RotExample> =
        listOf(
            RotExample(
                name = "hello",
                title = "Hello, templates and arithmetic",
                source =
                    """
                    val name = "Rotlang"
                    print("Hello, ${'$'}name!")
                    print("2 + 3 * 4 = ${'$'}{2 + 3 * 4}")
                    """.trimIndent(),
                expectedOutput = listOf("Hello, Rotlang!", "2 + 3 * 4 = 14"),
            ),
            RotExample(
                name = "fibonacci",
                title = "Recursive and iterative Fibonacci",
                source =
                    """
                    fun fib(n: Int): Int {
                        if n < 2 { return n }
                        return fib(n - 1) + fib(n - 2)
                    }
                    fun main(): List<Int> {
                        return map(range(10)) { fib(it) }
                    }
                    print(main())
                    """.trimIndent(),
                expectedOutput = listOf("[0, 1, 1, 2, 3, 5, 8, 13, 21, 34]"),
                expectedMain =
                    RotValue.ListValue(
                        listOf(0L, 1, 1, 2, 3, 5, 8, 13, 21, 34).map { RotValue.IntValue(it) },
                    ),
            ),
            RotExample(
                name = "tail-recursion",
                title = "Tail calls do not grow the stack",
                source =
                    """
                    fun sumTo(n: Int, acc: Int): Int {
                        if n == 0 { return acc }
                        return sumTo(n - 1, acc + n)
                    }
                    fun main(): Int { return sumTo(100000, 0) }
                    print(main())
                    """.trimIndent(),
                expectedOutput = listOf("5000050000"),
                expectedMain = RotValue.IntValue(5000050000),
            ),
            RotExample(
                name = "closures",
                title = "Closures capture by value",
                source =
                    """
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
                expectedOutput = listOf("11", "12", "101"),
            ),
            RotExample(
                name = "higher-order",
                title = "map/filter/reduce pipelines",
                source =
                    """
                    val numbers = range(1, 21)
                    val evens = filter(numbers) { it % 2 == 0 }
                    val squares = map(evens) { it * it }
                    val total = reduce(squares, 0) { acc, n -> acc + n }
                    print(evens)
                    print(total)
                    print(numbers |> filter { it % 3 == 0 } |> sum())
                    """.trimIndent(),
                expectedOutput = listOf("[2, 4, 6, 8, 10, 12, 14, 16, 18, 20]", "1540", "63"),
            ),
            RotExample(
                name = "maps",
                title = "Maps as records",
                source =
                    """
                    var player = {name: "Ada", hp: 30, pos: [4, 7]}
                    player.hp = player.hp - 12
                    player["shield"] = true
                    print(player.name + " hp=" + str(player.hp))
                    print(keys(player))
                    print(getOr(player, "mana", 0))
                    print(player.missing ?: "none")
                    """.trimIndent(),
                expectedOutput =
                    listOf(
                        "Ada hp=18",
                        "[name, hp, pos, shield]",
                        "0",
                        "none",
                    ),
            ),
            RotExample(
                name = "match",
                title = "Pattern matching",
                source =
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
                    """.trimIndent(),
                expectedOutput =
                    listOf(
                        "zero",
                        "small",
                        "medium",
                        "big int 42",
                        "string of 7",
                        "something else",
                    ),
            ),
            RotExample(
                name = "exceptions",
                title = "try/catch/throw",
                source =
                    """
                    fun risky(n: Int): Int {
                        if n < 0 { throw {code: 400, message: "negative"} }
                        return 100 / n
                    }
                    for n in [4, 0, -1] {
                        try {
                            print(risky(n))
                        } catch (e) {
                            print("caught: " + str(e))
                        }
                    }
                    """.trimIndent(),
                expectedOutput =
                    listOf(
                        "25",
                        "caught: {message: Division by zero in '/', kind: DivisionByZero, line: 3, column: 16}",
                        "caught: {code: 400, message: negative}",
                    ),
            ),
            RotExample(
                name = "generators",
                title = "Generators with yield",
                source =
                    """
                    fun squares(limit: Int) {
                        for n in 1..limit {
                            yield n * n
                        }
                    }
                    fun evens(limit: Int) {
                        var n = 0
                        while n < limit {
                            n += 2
                            yield n
                        }
                    }
                    print(squares(5))
                    print(evens(10))
                    print(sum(squares(4)))
                    """.trimIndent(),
                expectedOutput = listOf("[1, 4, 9, 16, 25]", "[2, 4, 6, 8, 10]", "30"),
            ),
            RotExample(
                name = "sorting",
                title = "Quicksort with closures",
                source =
                    """
                    fun quicksort(items: List<Int>): List<Int> {
                        if len(items) <= 1 { return items }
                        val pivot = items[0]
                        val rest = drop(items, 1)
                        val smaller = filter(rest) { it < pivot }
                        val bigger = filter(rest) { it >= pivot }
                        return quicksort(smaller) + [pivot] + quicksort(bigger)
                    }
                    print(quicksort([9, 3, 7, 1, 8, 2, 6, 5, 4, 0]))
                    print(sortBy(["banana", "kiwi", "fig"]) { len(it) })
                    """.trimIndent(),
                expectedOutput = listOf("[0, 1, 2, 3, 4, 5, 6, 7, 8, 9]", "[fig, kiwi, banana]"),
            ),
            RotExample(
                name = "strings",
                title = "String processing",
                source =
                    """
                    val text = "  The quick brown fox  "
                    print(trim(text))
                    print(upper("rotlang"))
                    print(split("a,b,c", ","))
                    print(join(["x", "y", "z"], "-"))
                    print(replace("hello world", "world", "rotlang"))
                    print("fox" in text)
                    print(substring("rotlang", 3))
                    """.trimIndent(),
                expectedOutput =
                    listOf(
                        "The quick brown fox",
                        "ROTLANG",
                        "[a, b, c]",
                        "x-y-z",
                        "hello rotlang",
                        "true",
                        "lang",
                    ),
            ),
            RotExample(
                name = "json",
                title = "JSON round trip",
                source =
                    """
                    val data = jsonParse("{\"name\": \"Ada\", \"scores\": [10, 20, 30], \"active\": true}")
                    print(data.name)
                    print(sum(data.scores))
                    print(jsonStringify({total: sum(data.scores), ok: data.active}))
                    """.trimIndent(),
                expectedOutput = listOf("Ada", "60", "{\"total\":60,\"ok\":true}"),
            ),
            RotExample(
                name = "regex",
                title = "Regular expressions",
                source =
                    """
                    print(regexMatch("[a-z]+[0-9]+", "abc123"))
                    print(regexFind("[0-9]+", "order 66 items"))
                    print(regexReplace("[aeiou]", "rotlang", "*"))
                    """.trimIndent(),
                expectedOutput = listOf("true", "66", "r*tl*ng"),
            ),
            RotExample(
                name = "nullable",
                title = "Nullables, safe access and elvis",
                source =
                    """
                    fun findUser(id: Int): Map<String, Any>? {
                        if id == 1 { return {name: "Ada", email: "ada@example.com"} }
                        return null
                    }
                    val ada = findUser(1)
                    val ghost = findUser(99)
                    print(ada?.name ?: "unknown")
                    print(ghost?.name ?: "unknown")
                    print(ghost?.["email"] ?: "no email")
                    """.trimIndent(),
                expectedOutput = listOf("Ada", "unknown", "no email"),
            ),
            RotExample(
                name = "generics",
                title = "Generic functions",
                source =
                    """
                    fun identity<T>(value: T): T { return value }
                    fun firstOr<T>(items: List<T>, fallback: T): T {
                        if isEmpty(items) { return fallback }
                        return items[0]
                    }
                    print(identity(42))
                    print(identity("text"))
                    print(firstOr([7, 8], 0))
                    print(firstOr([], "empty"))
                    """.trimIndent(),
                expectedOutput = listOf("42", "text", "7", "empty"),
            ),
            RotExample(
                name = "defaults-named",
                title = "Default and named arguments",
                source =
                    """
                    fun greet(name: String, greeting: String = "Hello", punct: String = "!"): String {
                        return greeting + ", " + name + punct
                    }
                    print(greet("Ada"))
                    print(greet("Ada", punct = "?"))
                    print(greet(name = "Grace", greeting = "Hi"))
                    """.trimIndent(),
                expectedOutput = listOf("Hello, Ada!", "Hello, Ada?", "Hi, Grace!"),
            ),
            RotExample(
                name = "destructuring",
                title = "Destructuring declarations",
                source =
                    """
                    val [x, y, z] = [10, 20, 30]
                    val {name, hp} = {name: "Ada", hp: 30}
                    print(x + y + z)
                    print(name + " " + str(hp))
                    for [key, value] in entries({a: 1, b: 2}) {
                        print(key + "=" + str(value))
                    }
                    """.trimIndent(),
                expectedOutput = listOf("60", "Ada 30", "a=1", "b=2"),
            ),
            RotExample(
                name = "spread",
                title = "Spread in list and map literals",
                source =
                    """
                    val base = [1, 2, 3]
                    val extended = [0, ...base, 4]
                    val defaults = {volume: 10, muted: false}
                    val settings = {...defaults, volume: 3}
                    print(extended)
                    print(settings)
                    """.trimIndent(),
                expectedOutput = listOf("[0, 1, 2, 3, 4]", "{volume: 3, muted: false}"),
            ),
            RotExample(
                name = "bitwise",
                title = "Bitwise operations and flags",
                source =
                    """
                    val read = 1
                    val write = 2
                    val execute = 4
                    val permissions = read | execute
                    print(permissions & write)
                    print(permissions & execute)
                    print(1 << 10)
                    print(255 >> 4)
                    print(~0)
                    print(2 ** 16)
                    """.trimIndent(),
                expectedOutput = listOf("0", "4", "1024", "15", "-1", "65536"),
            ),
            RotExample(
                name = "game-loop",
                title = "A tiny game entity update",
                source =
                    """
                    var entities = [
                        {name: "player", x: 0.0, vx: 2.5, hp: 100},
                        {name: "enemy", x: 10.0, vx: -1.0, hp: 30},
                    ]
                    fun tick(dt: Float) {
                        var updated = []
                        for entity in entities {
                            var next = entity
                            next = mapPut(next, "x", entity.x + entity.vx * dt)
                            updated = push(updated, next)
                        }
                        entities = updated
                    }
                    tick(0.5)
                    tick(0.5)
                    for entity in entities {
                        print(entity.name + " at " + str(entity.x))
                    }
                    """.trimIndent(),
                expectedOutput = listOf("player at 2.5", "enemy at 9.0"),
            ),
            RotExample(
                name = "state-machine",
                title = "State machine with when",
                source =
                    """
                    fun transition(state: String, event: String): String {
                        return when (state) {
                            "idle" -> when (event) {
                                "start" -> "running"
                                else -> "idle"
                            }
                            "running" -> when (event) {
                                "pause" -> "paused"
                                "stop" -> "idle"
                                else -> "running"
                            }
                            "paused" -> when (event) {
                                "resume" -> "running"
                                "stop" -> "idle"
                                else -> "paused"
                            }
                            else -> "idle"
                        }
                    }
                    var state = "idle"
                    for event in ["start", "pause", "resume", "stop"] {
                        state = transition(state, event)
                        print(event + " -> " + state)
                    }
                    """.trimIndent(),
                expectedOutput =
                    listOf(
                        "start -> running",
                        "pause -> paused",
                        "resume -> running",
                        "stop -> idle",
                    ),
            ),
            RotExample(
                name = "word-count",
                title = "Word frequency with maps",
                source =
                    """
                    val text = "the cat sat on the mat the cat"
                    var counts = {}
                    for word in split(text, " ") {
                        counts[word] = getOr(counts, word, 0) + 1
                    }
                    for key in sort(keys(counts)) {
                        print(key + ": " + str(counts[key]))
                    }
                    """.trimIndent(),
                expectedOutput = listOf("cat: 2", "mat: 1", "on: 1", "sat: 1", "the: 3"),
            ),
            RotExample(
                name = "matrix",
                title = "Nested lists as a matrix",
                source =
                    """
                    fun transpose(matrix) {
                        var result = []
                        for col in range(len(matrix[0])) {
                            var row = []
                            for r in range(len(matrix)) {
                                row = push(row, matrix[r][col])
                            }
                            result = push(result, row)
                        }
                        return result
                    }
                    print(transpose([[1, 2, 3], [4, 5, 6]]))
                    """.trimIndent(),
                expectedOutput = listOf("[[1, 4], [2, 5], [3, 6]]"),
            ),
            RotExample(
                name = "memoize",
                title = "Memoisation with a closure cache",
                source =
                    """
                    fun memoize(f) {
                        var cache = {}
                        return { n ->
                            val key = str(n)
                            if hasKey(cache, key) { return cache[key] }
                            val value = f(n)
                            cache = mapPut(cache, key, value)
                            return value
                        }
                    }
                    val square = memoize { it * it }
                    print(square(9))
                    print(square(9))
                    print(square(12))
                    """.trimIndent(),
                expectedOutput = listOf("81", "81", "144"),
            ),
            RotExample(
                name = "compose",
                title = "Function composition",
                source =
                    """
                    val shout = compose({ it + "!" }, { upper(it) })
                    print(shout("rotlang"))
                    val addOne = { n: Int -> n + 1 }
                    val double = { n: Int -> n * 2 }
                    print(map([1, 2, 3], compose(double, addOne)))
                    print(apply({ a, b -> a + b }, [20, 22]))
                    """.trimIndent(),
                expectedOutput = listOf("ROTLANG!", "[4, 6, 8]", "42"),
            ),
        )

    public fun byName(name: String): RotExample? = all.firstOrNull { it.name == name }
}
