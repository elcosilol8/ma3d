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
            "object-singleton-typed" to
                """
                object Audio {
                    fun play(name: String): String {
                        plays += 1
                        return name + "@" + str(volume)
                    }
                    var volume: Float = 0.8
                    var plays: Int = 0
                }
                enum class Kind(val score: Int) { BAT(10), BRUTE(50) }
                print(Audio.play("hit"))
                Audio.volume = 0.5
                print(Audio.play("coin"))
                print(Audio.plays)
                print(Kind.BRUTE.score)
                print(Kind.valueOf("BAT").ordinal)
                print(len(Kind.entries))
                """.trimIndent(),
            "numeric-flavour-exact" to
                """
                fun extraBolts(upMultishot: Int): Int = min(2, upMultishot)
                print(extraBolts(5))
                print(typeOf(min(1, 2)))
                print(typeOf(min(1, 2.0)))
                print(max(9007199254740993, 1))
                print(clamp(250, 0, 100))
                print(clamp(2.5, 0, 2))
                print(abs(-7))
                print(sum([1, 2, 3]))
                print(product([2, 3, 4]))
                print(sum([1.5, 2]))
                print(floor(1.9))
                print(reverse("cat"))
                print(reverse([1, 2, 3]))
                """.trimIndent(),
            "negated-tests-and-narrowing" to
                """
                sealed class Shape {
                    data class Circle(val radius: Float) : Shape
                    data class Square(val side: Float) : Shape
                }
                fun label(shape: Shape): String {
                    if (shape !is Circle) { return "not round" }
                    return "round " + str(shape.radius)
                }
                print(label(Circle(2.0)))
                print(label(Square(3.0)))
                print(5 !in [1, 2, 3])
                print(2 !in [1, 2, 3])
                val name: String? = "rot"
                print(name != null && name.length > 2)
                val missing: String? = null
                print(missing == null || missing.length > 2)
                """.trimIndent(),
            "method-dispatch-typed" to
                """
                data class Player(var hp: Int) {
                    fun heal(amount: Int): Int = hp + amount
                }
                data class Enemy(var hp: Int) {
                    fun bite(): Int = hp * 2
                }
                val hero = Player(30)
                val healed = hero.copy(hp = hero.heal(12))
                print(healed.hp)
                print(Enemy(7).bite())
                print(healed.toString())
                print(healed.hashCode() == Player(42).hashCode())
                """.trimIndent(),
            "operators-infix-destructuring" to
                """
                data class Vec(val x: Float, val y: Float)
                infix fun Int.plusTimes(other: Int): Int = this + other * 10
                operator fun Vec.plus(other: Vec): Vec = Vec(x + other.x, y + other.y)
                operator fun Vec.unaryMinus(): Vec = Vec(-x, -y)
                data class Player(val name: String, var hp: Int = 100) {
                    companion object {
                        fun create(name: String): Player = Player(name, 50)
                    }
                }
                val sum = Vec(1.0, 2.0) + Vec(3.0, 4.0)
                print(sum.x)
                print(sum.y)
                print(-Vec(1.0, -2.0))
                print(1 plusTimes 2)
                val hurt = Player.create("Ada").copy(hp = 30)
                val (name, hp) = hurt
                print(name)
                print(hp)
                print(hurt.toString())
                """.trimIndent(),
            "delegates-lazy-observable" to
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
                print(config.volume)
                print(config.volume)
                print(lazyRuns)
                hp = 80
                hp -= 30
                print(hp)
                print(observed)
                """.trimIndent(),
            "generator-and-safe-access" to
                """
                fun squares(limit: Int) {
                    var n = 1
                    while (n <= limit) {
                        yield n * n
                        n += 1
                    }
                }
                print(squares(4))
                val maybe: List<Int>? = null
                print(maybe?.length)
                val present: List<Int>? = [10, 20]
                print(present?.[1])
                print(present?.length)
                val config: Map? = {volume: 7}
                print(config?.volume)
                val empty: Map? = null
                print(empty?.volume ?: -1)
                """.trimIndent(),
            "receiver-and-trailing-lambdas" to
                """
                fun applyTwice(value: Int, transform: (Int) -> Int): Int =
                    transform(transform(value))
                fun configure(id: Int, build: Int.() -> Any): Int {
                    build(id)
                    return id
                }
                var configured = 0
                var receiverSeen = 0
                print(applyTwice(3) { it * 2 })
                configure(41) { configured = it + 1 }
                configure(9) { receiverSeen = this }
                print(configured)
                print(receiverSeen)
                val smaller: (Int, Int) -> Int = min
                print(smaller(3, 7))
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
            "bitwise-xorshift-deterministic" to
                """
                fun nextState(state: Int): Int {
                    var x = state & 4294967295
                    x = (x ^ ((x << 13) & 4294967295)) & 4294967295
                    x = x ^ (x >> 17)
                    x = (x ^ ((x << 5) & 4294967295)) & 4294967295
                    return x
                }
                var state = 1
                var i = 0
                while (i < 3) {
                    state = nextState(state)
                    print(state % 100)
                    i += 1
                }
                print(0xFF & 0x0F)
                print(5 | 2)
                print(~0)
                """.trimIndent(),
            "sealed-when-and-enum-entries" to
                """
                sealed class Shape {
                    data class Circle(val radius: Float) : Shape
                    data class Square(val side: Float) : Shape
                }
                fun area(shape: Shape): Float {
                    return when (shape) {
                        is Circle -> 3.0 * shape.radius * shape.radius
                        is Square -> shape.side * shape.side
                        else -> 0.0
                    }
                }
                print(area(Circle(2.0)))
                print(area(Square(3.0)))
                enum class Kind(val score: Int) { BAT(10), BRUTE(50) }
                print(len(Kind.entries))
                print(Kind.valueOf("BRUTE").score)
                var total = 0
                for (kind in Kind.entries) {
                    total += kind.score
                }
                print(total)
                """.trimIndent(),
            "string-and-list-building" to
                """
                var parts = []
                var i = 1
                while (i <= 4) {
                    parts = parts + ["item" + str(i)]
                    i += 1
                }
                print(join(parts, ","))
                print(reverse(parts))
                print(sort([3, 1, 2]))
                print(sum([1, 2, 3, 4]))
                print(product([2, 3, 4]))
                print(sum([0.5, 1.5]))
                val text = "rotlang"
                print(substring(text, 0, 3))
                print(upper(text))
                print(split("a,b,c", ","))
                """.trimIndent(),
        )

    /**
     * Coroutine/named-argument conformance: the VM side drains the
     * scheduler with runUntilIdle, the native binary drains its own
     * after the initializer; outputs must match line for line.
     */
    public val coroutinePrograms: List<Pair<String, String>> =
        listOf(
            "coroutine-patrol-order" to
                """
                suspend fun patrol(id: Int) {
                    print("start" + str(id))
                    delayTicks(2)
                    print("mid" + str(id))
                    delayTicks(1)
                    print("end" + str(id))
                }
                launch { patrol(1) }
                launch { patrol(2) }
                """.trimIndent(),
            "coroutine-async-await" to
                """
                suspend fun compute(n: Int): Int {
                    delayTicks(n)
                    return n * n
                }
                suspend fun main2() {
                    val a = async { compute(3) }
                    val b = async { compute(1) }
                    print(await(b))
                    print(await(a))
                    print(joinAll([async { compute(2) }, async { compute(4) }]))
                    val failing = async { throw {kind: "Boom", message: "nope"} }
                    val result = awaitResult(failing)
                    print(result.ok)
                    print(result.error.kind)
                }
                launch { main2() }
                """.trimIndent(),
            "coroutine-channels" to
                """
                suspend fun producer(ch: Int) {
                    for (i in 1..3) {
                        send(ch, i * 10)
                    }
                    closeChannel(ch)
                }
                suspend fun consumer(ch: Int) {
                    var open = true
                    while (open) {
                        try {
                            print(receive(ch))
                        } catch (e) {
                            print(e.kind)
                            open = false
                        }
                    }
                }
                val ch = channel(1)
                launch { producer(ch) }
                launch { consumer(ch) }
                """.trimIndent(),
            "coroutine-cancellation" to
                """
                suspend fun worker() {
                    try {
                        delayTicks(10)
                        print("worker finished")
                    } catch (e) {
                        print("worker caught " + e.kind)
                    }
                }
                suspend fun boss() {
                    val task = launch { worker() }
                    delayTicks(2)
                    print(cancelTask(task))
                    print(taskState(task))
                }
                launch { boss() }
                """.trimIndent(),
            "coroutine-scope-timeout" to
                """
                suspend fun slow(): Int {
                    delayTicks(5)
                    return 99
                }
                suspend fun run() {
                    val scoped = coroutineScope {
                        val inner = async { slow() }
                        await(inner) + 1
                    }
                    print(scoped)
                    print(withTimeout(2) { slow() })
                    print(withTimeout(10) { slow() })
                }
                launch { run() }
                """.trimIndent(),
            "coroutine-structured-children" to
                """
                suspend fun child(name: String, ticks: Int) {
                    delayTicks(ticks)
                    print("child " + name)
                }
                suspend fun parent() {
                    launch { child("a", 2) }
                    launch { child("b", 1) }
                    print("parent body done")
                }
                launch { parent() }
                """.trimIndent(),
            "named-arguments-everywhere" to
                """
                print(clamp(value = 15, low = 0, high = 10))
                print(clamp(high = 10, value = -3, low = 0))
                print(substring(text = "rotlang", start = 3))
                print(substring(end = 3, text = "rotlang", start = 0))
                val add = { a, b -> a + b }
                print(add(b = 2, a = 40))
                print(reduce(list = [1, 2, 3], initial = 100) { acc, n -> acc + n })
                print(join(parts = ["a", "b"], separator = "-"))
                fun greet(name: String = "world", punct: String = "!"): String {
                    return "hi " + name + punct
                }
                val greeter = greet
                print(greet(punct = "?"))
                print(greeter(name = "rot", punct = "."))
                """.trimIndent(),
            "coroutine-supervisor" to
                """
                suspend fun failing() {
                    delayTicks(1)
                    throw "child boom"
                }
                suspend fun parent() {
                    supervisorLaunch { failing() }
                    delayTicks(3)
                    print("parent alive")
                }
                launch { parent() }
                """.trimIndent(),
            "coroutine-rendezvous-channel" to
                """
                suspend fun sender(ch: Int) {
                    print("before send")
                    send(ch, 7)
                    print("after send")
                }
                suspend fun receiver(ch: Int) {
                    delayTicks(2)
                    print(receive(ch))
                    print(tryReceive(ch))
                    print(trySend(ch, 9))
                    print(tryReceive(ch))
                }
                val ch = channel(0)
                launch { sender(ch) }
                launch { receiver(ch) }
                """.trimIndent(),
            "coroutine-match-elvis" to
                """
                suspend fun classify(n: Int): String {
                    delayTicks(1)
                    return when (n) {
                        0 -> "zero"
                        1 -> "one"
                        else -> "many"
                    }
                }
                suspend fun run() {
                    for (n in [0, 1, 5]) {
                        print(classify(n))
                    }
                    val maybe: Int? = null
                    print(maybe ?: classify(1))
                    print(if (true) classify(0) else "no")
                }
                launch { run() }
                """.trimIndent(),
            "coroutine-joinall-error" to
                """
                suspend fun okTask(): Int {
                    delayTicks(1)
                    return 1
                }
                suspend fun badTask(): Int {
                    delayTicks(2)
                    throw {kind: "Bad", message: "broken"}
                }
                suspend fun run() {
                    try {
                        print(joinAll([async { okTask() }, async { badTask() }]))
                    } catch (e) {
                        print("caught " + e.kind)
                    }
                    print(currentTask())
                }
                launch { run() }
                """.trimIndent(),
            "coroutine-try-loop-break" to
                """
                suspend fun ticker() {
                    var i = 0
                    while (true) {
                        i += 1
                        try {
                            if (i == 3) { throw "stop" }
                            print("tick " + str(i))
                        } catch (e) {
                            print("caught " + str(e))
                            break
                        }
                        delayTicks(1)
                    }
                    print("done")
                }
                launch { ticker() }
                """.trimIndent(),
        )
}
