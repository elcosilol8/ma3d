package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.vm.LoadResult
import dev.ma3d.rotlang.vm.ScriptModule
import dev.ma3d.rotlang.vm.VmResult
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class StdlibExpansionTest {
    private fun assertNear(
        expected: Double,
        actual: Double,
        epsilon: Double = 1e-9,
    ) {
        assertTrue(abs(expected - actual) <= epsilon, "expected $expected, got $actual")
    }

    private fun runScript(source: String): List<String> {
        val registry = HostRegistry()
        RotlangStdlib.registerAll(registry)
        val module = ScriptModule(registry)
        val load = module.load(source)
        assertTrue(load is LoadResult.Ok, "load: $load")
        if ("main" in module.functionNames()) {
            val result = module.call("main")
            assertTrue(result is VmResult.Ok, "main: $result")
        }
        return module.output
    }

    @Test
    public fun mathHelpers() {
        assertNear(0.5, RotMath.smoothstep(0.0, 1.0, 0.5))
        assertNear(0.0, RotMath.smoothstep(0.0, 1.0, -1.0))
        assertNear(1.0, RotMath.smoothstep(0.0, 1.0, 2.0))
        assertNear(15.0, RotMath.remap(5.0, 0.0, 10.0, 10.0, 20.0))
        assertNear(350.0, RotMath.wrap(-10.0, 0.0, 360.0))
        assertNear(10.0, RotMath.wrap(370.0, 0.0, 360.0))
        assertNear(2.0, RotMath.pingPong(8.0, 3.0))
        assertEquals(6L, RotMath.gcd(12, 18))
        assertEquals(36L, RotMath.lcm(12, 18))
        assertTrue(RotMath.isPrime(97))
        assertFalse(RotMath.isPrime(91))
        assertEquals(listOf(2, 3, 5, 7, 11, 13), RotMath.primesUpTo(15))
        assertEquals(120L, RotMath.factorial(5))
        assertEquals(55L, RotMath.fibonacci(10))
        assertNear(0.0, RotMath.easeInOutQuad(0.0))
        assertNear(1.0, RotMath.easeInOutQuad(1.0))
        assertNear(0.5, RotMath.easeInOutQuad(0.5))
    }

    @Test
    public fun statisticsAndRegression() {
        val values = listOf(1.0, 2.0, 3.0, 4.0)
        assertNear(2.5, RotMath.mean(values))
        assertNear(2.5, RotMath.median(values))
        assertNear(1.6666666667, RotMath.variance(values), 1e-9)
        assertNear(1.2909944487, RotMath.stddev(values), 1e-9)
        assertNear(4.0, RotMath.percentile(values, 100.0))
        val regression =
            RotMath.linearRegression(
                listOf(1.0, 2.0, 3.0),
                listOf(3.0, 5.0, 7.0),
            )
        assertNear(2.0, regression.first)
        assertNear(1.0, regression.second)
        assertNear(1.0, RotMath.correlation(listOf(1.0, 2.0, 3.0), listOf(2.0, 4.0, 6.0)))
    }

    @Test
    public fun vectorsRationalComplexColor() {
        val a = Vec2(3.0, 4.0)
        assertNear(5.0, a.length())
        assertNear(11.0, a.dot(Vec2(1.0, 2.0)))
        assertEquals(Vec2(4.0, 6.0), a + Vec2(1.0, 2.0))
        assertNear(1.0, a.normalized().length())
        assertNear(5.0, a.distanceTo(Vec2(0.0, 0.0)))
        val v3 = Vec3(1.0, 0.0, 0.0).cross(Vec3(0.0, 1.0, 0.0))
        assertEquals(Vec3(0.0, 0.0, 1.0), v3)
        assertEquals(Rational.of(1, 2), Rational.of(2, 4))
        assertEquals(Rational.of(5, 6), Rational.of(1, 2) + Rational.of(1, 3))
        assertEquals(Rational.of(1, 6), Rational.of(1, 2) * Rational.of(1, 3))
        val complex = Complex(1.0, 2.0) * Complex(3.0, 4.0)
        assertNear(-5.0, complex.real)
        assertNear(10.0, complex.imaginary)
        val red = RotColor.fromHex("#ff0000")!!
        assertNear(1.0, red.r)
        assertEquals("#ff0000", red.toHex())
        val mixed = red.lerp(RotColor(0.0, 0.0, 1.0), 0.5)
        assertNear(0.5, mixed.r)
        assertNear(0.5, mixed.b)
    }

    @Test
    public fun noiseIsDeterministic() {
        assertEquals(RotMath.valueNoise(0, 1.5, 2.5), RotMath.valueNoise(0, 1.5, 2.5))
        val value = RotMath.fbm(0, 3.25, 7.75)
        assertTrue(value in 0.0..1.0, "fbm: $value")
        assertTrue(RotMath.valueNoise(1, 0.5, 0.0) in 0.0..1.0)
    }

    @Test
    public fun stringAlgorithms() {
        assertEquals(3, RotStrings.levenshtein("kitten", "sitting"))
        assertEquals(0, RotStrings.levenshtein("same", "same"))
        assertNear(1.0, RotStrings.similarity("abc", "abc"))
        assertEquals(listOf(0, 4), RotStrings.kmpSearch("abxxab", "ab"))
        assertEquals("ace", RotStrings.lcs("abcde", "ace"))
        assertTrue(RotStrings.isPalindrome("racecar"))
        assertFalse(RotStrings.isPalindrome("hello"))
        assertEquals("helloWorld", RotStrings.toCamelCase("hello_world"))
        assertEquals("hello_world", RotStrings.toSnakeCase("helloWorld"))
        assertEquals("HelloWorld", RotStrings.toPascalCase("hello-world"))
        assertEquals("hello-world", RotStrings.slugify("Hello, World!"))
        assertEquals("1.5 KiB", RotStrings.humanBytes(1536))
        assertEquals("1,234,567", RotStrings.groupDigits(1234567))
        assertEquals("hello Ada", RotStrings.template("hello {name}", mapOf("name" to "Ada")))
        assertTrue(RotStrings.wrap("one two three four", 7).all { it.length <= 7 })
        assertEquals("hel…", RotStrings.truncate("hello world", 4))
    }

    @Test
    public fun collectionsAlgorithms() {
        assertEquals(2, RotCollections.binarySearch(listOf(1, 3, 5, 7), 5))
        assertTrue(RotCollections.binarySearch(listOf(1, 3, 5), 4) < 0)
        assertEquals(
            listOf(listOf(1, 2), listOf(3)),
            RotCollections.chunked(listOf(1, 2, 3), 2),
        )
        assertEquals(6, RotCollections.permutations(listOf(1, 2, 3)).size)
        assertEquals(3, RotCollections.combinations(listOf(1, 2, 3), 2).size)
        assertEquals(8, RotCollections.powerSet(listOf(1, 2, 3)).size)
        assertEquals(listOf(1, 2, 3), RotCollections.quickSort(listOf(3, 1, 2)))
        assertEquals(
            listOf(1, 2),
            RotCollections.smallest(listOf(5, 1, 4, 2), 2),
        )
        assertEquals(
            listOf(5, 4),
            RotCollections.largest(listOf(5, 1, 4, 2), 2),
        )
        assertEquals(listOf(3, 1, 2), RotCollections.rotate(listOf(1, 2, 3), 2))
        assertEquals(
            listOf(listOf(1, 3), listOf(2, 4)),
            RotCollections.transpose(listOf(listOf(1, 2), listOf(3, 4))),
        )
        assertEquals(
            mapOf(1 to 2, 2 to 1),
            RotCollections.frequencies(listOf(1, 1, 2)),
        )
    }

    @Test
    public fun heapDequeTrieUnionFindLru() {
        val heap = RotHeap<Int>(naturalOrder())
        listOf(5, 1, 4, 2, 3).forEach { heap.push(it) }
        assertEquals(listOf(1, 2, 3, 4, 5), heap.drainSorted())
        val queue = RotPriorityQueue<String>()
        queue.push("low", 10.0)
        queue.push("high", 1.0)
        queue.push("mid", 5.0)
        assertEquals("high", queue.pop())
        assertEquals("mid", queue.pop())

        val deque = RotDeque<Int>()
        deque.pushBack(2)
        deque.pushFront(1)
        deque.pushBack(3)
        assertEquals(listOf(1, 2, 3), deque.toList())
        assertEquals(1, deque.popFront())
        assertEquals(3, deque.popBack())
        assertEquals(2, deque.peekFront())

        val trie = RotTrie()
        listOf("apple", "app", "application", "banana").forEach { trie.insert(it) }
        assertTrue(trie.contains("app"))
        assertFalse(trie.contains("appl"))
        assertTrue(trie.hasPrefix("appl"))
        assertEquals(listOf("app", "apple", "application"), trie.completions("app"))
        assertTrue(trie.remove("app"))
        assertFalse(trie.contains("app"))
        assertTrue(trie.contains("apple"))

        val unionFind = RotUnionFind(5)
        unionFind.union(0, 1)
        unionFind.union(1, 2)
        assertTrue(unionFind.connected(0, 2))
        assertFalse(unionFind.connected(0, 3))
        assertEquals(3, unionFind.components)

        val lru = RotLruCache<String, Int>(2)
        lru.put("a", 1)
        lru.put("b", 2)
        assertEquals(1, lru.get("a"))
        lru.put("c", 3)
        assertNull(lru.get("b"))
        assertEquals(1, lru.get("a"))
        assertEquals(3, lru.get("c"))
    }

    @Test
    public fun graphAlgorithms() {
        val graph = RotGraph<String>()
        graph.addEdge("a", "b", 1.0)
        graph.addEdge("b", "c", 2.0)
        graph.addEdge("a", "c", 10.0)
        assertEquals(listOf("a", "b", "c"), graph.dijkstra("a", "c"))
        assertNear(3.0, graph.shortestDistance("a", "c")!!)
        assertEquals(setOf("a", "b", "c"), graph.bfs("a").toSet())
        assertTrue(graph.hasCycle())
        val directed = RotGraph<String>(directed = true)
        directed.addEdge("a", "b")
        directed.addEdge("b", "c")
        assertEquals(listOf("a", "b", "c"), directed.topologicalSort())
        assertFalse(directed.hasCycle())
        directed.addEdge("c", "a")
        assertNull(directed.topologicalSort())
        assertTrue(directed.hasCycle())
    }

    @Test
    public fun stateMachineAndEventBus() {
        val machine = RotStateMachine<String, String>("idle")
        machine.on("idle", "start", "running")
        machine.on("running", "stop", "idle")
        assertEquals("running", machine.fire("start"))
        assertNull(machine.fire("start"))
        assertEquals("idle", machine.fire("stop"))
        assertEquals(listOf("idle", "running", "idle"), machine.history)

        val bus = RotEventBus()
        var received = 0
        bus.on("hit") { received++ }
        bus.once("hit") { received += 10 }
        assertEquals(2, bus.emit("hit", RotValue.IntValue(1)))
        assertEquals(1, bus.emit("hit", RotValue.IntValue(2)))
        assertEquals(12, received)
    }

    @Test
    public fun dateTimeMath() {
        val date = RotDateTime.parse("2026-12-30")!!
        assertEquals(2026, date.year)
        assertEquals(12, date.month)
        assertEquals(30, date.day)
        val next = date.plusDays(2)
        assertEquals("2027-01-01", next.toDateString())
        assertEquals(2L, date.daysUntil(next))
        assertEquals(date, RotDateTime.fromEpochSeconds(date.epochSeconds()))
        assertEquals("2026/12/30", date.format("yyyy/MM/dd"))
        assertTrue(RotDateTime.isLeap(2024))
        assertFalse(RotDateTime.isLeap(2026))
        assertEquals(29, RotDateTime.daysInMonth(2024, 2))
        assertNull(RotDateTime.parse("2026-13-01"))
        assertNull(RotDateTime.parse("not a date"))
        assertEquals("2m 5s", RotDuration.seconds(125.0).human())
        assertEquals("500ms", RotDuration.millis(500.0).human())
    }

    @Test
    public fun randomDistributionsAreSeeded() {
        val a = RotRandom(42)
        val b = RotRandom(42)
        assertEquals(
            List(10) { a.nextDouble() },
            List(10) { b.nextDouble() },
        )
        val random = RotRandom(7)
        repeat(100) {
            assertTrue(random.nextInt(6) in 0..5)
            assertTrue(random.nextDouble() in 0.0..1.0)
        }
        val shuffled = RotRandom(1).shuffled(listOf(1, 2, 3, 4, 5))
        assertEquals(listOf(1, 2, 3, 4, 5), shuffled.sorted())
        assertEquals(3, RotRandom(1).sample(listOf(1, 2, 3, 4), 3).distinct().size)
        val gaussian = RotRandom(3)
        val samples = List(2000) { gaussian.gaussian(10.0, 2.0) }
        assertNear(10.0, RotMath.mean(samples), 0.3)
        assertEquals(
            "a",
            RotRandom(5).weightedChoice(listOf("a", "b"), listOf(1.0, 0.0)),
        )
    }

    @Test
    public fun fileSystemPathsEncodingCsv() {
        val fs = RotFileSystem()
        fs.write("data/save.txt", "hello")
        fs.append("data/save.txt", " world")
        assertEquals("hello world", fs.read("data/save.txt"))
        assertEquals(listOf("save.txt"), fs.list("data"))
        assertTrue(fs.copy("data/save.txt", "backup.txt"))
        assertTrue(fs.exists("backup.txt"))
        assertTrue(fs.delete("backup.txt"))
        assertFalse(fs.exists("backup.txt"))
        assertNull(fs.read("../escape.txt"))

        assertEquals("a/b/c.txt", RotPath.join("a", "b", "c.txt"))
        assertEquals("c", RotPath.stem("a/b/c.txt"))
        assertEquals("txt", RotPath.extension("a/b/c.txt"))
        assertEquals("a/b/c.json", RotPath.withExtension("a/b/c.txt", "json"))

        assertEquals("hello", RotEncoding.base64Decode(RotEncoding.base64Encode("hello")))
        assertEquals("hello", RotEncoding.hexDecode(RotEncoding.hexEncode("hello")))
        assertEquals("a b&c", RotEncoding.urlDecode(RotEncoding.urlEncode("a b&c")))
        assertEquals(
            "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824",
            RotEncoding.sha256("hello"),
        )
        assertEquals(RotEncoding.crc32("hello"), RotEncoding.crc32("hello"))
        assertTrue(RotEncoding.deterministicUuid(42).length == 36)

        val rows = RotCsv.parse("name,score\n\"Ada, A.\",10\nBo,7\n")
        assertEquals(listOf("name", "score"), rows[0])
        assertEquals(listOf("Ada, A.", "10"), rows[1])
        assertEquals(rows, RotCsv.parse(RotCsv.render(rows)))
        val withHeader = RotCsv.parseWithHeader("name,score\nAda,10\n")
        assertEquals("10", withHeader[0]["score"])
    }

    @Test
    public fun catalogIsCompleteAndUnique() {
        val catalog = RotlangStdlib.catalog()
        assertTrue(catalog.size > 60, "catalog size ${catalog.size}")
        assertEquals(catalog.size, catalog.map { it.name }.distinct().size)
        assertTrue(catalog.any { it.name == "levenshtein" })
        assertTrue(catalog.any { it.name == "fileRead" })
        assertTrue(catalog.any { it.name == "sha256" })
        assertTrue(catalog.all { it.signature.isNotBlank() && it.summary.isNotBlank() })
    }

    @Test
    public fun stdlibFromScripts() {
        val output =
            runScript(
                """
                fn main() {
                    print(clamp(15, 0, 10))
                    print(lerp(0.0, 10.0, 0.5))
                    print(slugify("Hello World"))
                    print(levenshtein("cat", "cut"))
                    print(sha256("hello") == sha256("hello"))
                    print(chunked([1, 2, 3, 4, 5], 2))
                    print(frequencies(["a", "b", "a"]))
                    print(csvParse("a,b\n1,2"))
                    print(dateParse("2026-12-30").day)
                    fileWrite("save.txt", "data")
                    print(fileRead("save.txt"))
                    print(fileExists("save.txt"))
                    print(jsonGet({player: {hp: 30}}, "player.hp"))
                    print(regexFindAll("[0-9]+", "a1b22"))
                    print(randInt(1))
                    print(gcd(12, 18))
                    print(isPrime(7))
                }
                """.trimIndent(),
            )
        assertEquals(
            listOf(
                // clamp(Int, Int, Int) keeps Int flavour (wave 8).
                "10",
                "5.0",
                "hello-world",
                "1",
                "true",
                "[[1, 2], [3, 4], [5]]",
                "{a: 2, b: 1}",
                "[[a, b], [1, 2]]",
                "30",
                "data",
                "true",
                "30",
                "[1, 22]",
                "0",
                "6",
                "true",
            ),
            output,
        )
    }

    @Test
    public fun scriptTestingRunner() {
        val report =
            RotTesting.runTests(
                """
                fn testAddition() { assertEqual(4, 2 + 2) }
                fn testFailure() { assertTrue(1 > 2) }
                fn helper() { return 1 }
                """.trimIndent(),
            )
        assertEquals(2, report.results.size)
        assertEquals(1, report.passed)
        assertEquals(1, report.failed)
        assertFalse(report.allPassed)
        assertTrue(report.render().contains("PASS testAddition"))
        val broken = RotTesting.runTests("fn testBroken( {")
        assertFalse(broken.allPassed)
        assertNull(RotTesting.snapshotDiff("same", "same"))
        assertTrue(RotTesting.snapshotDiff("a", "b")!!.contains("b"))
    }
}
